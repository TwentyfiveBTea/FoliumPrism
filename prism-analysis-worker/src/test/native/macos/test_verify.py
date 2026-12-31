import tempfile
import unittest
import zipfile
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import patch

import verify


class NativeTrialTest(unittest.TestCase):

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()

    def test_only_trial_copy_carries_the_build_digest(self):
        libraries = self.root / "distribution"
        libraries.mkdir()
        original = libraries / "prism-analysis-core-trial.jar"
        with zipfile.ZipFile(original, "w") as jar:
            jar.writestr("existing", "original")
        before = original.read_bytes()
        digest = "ae" * 20
        host = verify.prepare_host(libraries, self.root / "lib", digest)
        self.assertEqual(before, original.read_bytes())
        with zipfile.ZipFile(host / original.name) as jar:
            self.assertEqual(b"original", jar.read("existing"))
            self.assertEqual(digest.encode(), jar.read("META-INF/foliumprism/worker-macos-v3.cdhash"))
        with self.assertRaises(ValueError):
            verify.prepare_host(host, self.root / "second", digest)
        with self.assertRaises(ValueError):
            verify.prepare_host(libraries, self.root / "invalid", "bad")

    def test_reuse_existing_container_only_creates_a_private_ephemeral_subdirectory(self):
        container = self.root / "Container"
        data = container / "Data"
        data.mkdir(parents=True)
        existing = data / "user-file"
        existing.write_bytes(b"existing")
        with verify.container_scratch(container) as first, verify.container_scratch(container) as second:
            self.assertEqual(data, first.parent)
            self.assertNotEqual(first, second)
            self.assertEqual(0o700, first.stat().st_mode & 0o777)
        self.assertFalse(first.exists())
        self.assertFalse(second.exists())
        self.assertEqual(b"existing", existing.read_bytes())
        alias = self.root / "alias"
        alias.symlink_to(container, target_is_directory=True)
        with self.assertRaises(OSError), verify.container_scratch(alias):
            self.fail("不得跟随容器链接")
        nested = self.root / "nested"
        nested.mkdir()
        (nested / "Data").symlink_to(data, target_is_directory=True)
        with self.assertRaises(OSError), verify.container_scratch(nested):
            self.fail("不得跟随数据目录链接")

    def test_fixed_unrelated_empty_file_is_only_an_observation(self):
        def create_blank(command):
            action, path = command.split(" ", 1)
            self.assertEqual("empty", action)
            self.assertEqual(self.root / "platform-empty", Path(path))
            Path(path).touch(exist_ok=False)
            return 1

        self.assertTrue(verify.platform_blank(self.root, create_blank))
        self.assertFalse((self.root / "platform-empty").exists())
        self.assertFalse(verify.platform_blank(self.root, lambda command: 0))
        with self.assertRaises(RuntimeError):
            verify.platform_blank(self.root, lambda command: 1)
        (self.root / "platform-empty").write_bytes(b"existing")
        with self.assertRaises(FileExistsError):
            verify.platform_blank(self.root, create_blank)
        self.assertEqual(b"existing", (self.root / "platform-empty").read_bytes())

    def test_known_path_visibility_is_distinct_from_reading(self):
        marker = self.root / "synthetic-task"
        marker.touch()
        hidden = verify.observe_reads(lambda command: 0, [marker])
        visible = verify.observe_reads(lambda command: int(command.startswith("exists ")), [marker])
        self.assertEqual([0], hidden)
        self.assertEqual([1], visible)

    def test_known_paths_may_be_visible_but_reads_enumeration_and_writes_must_fail(self):
        def check(allowed, peer_result=1):
            def request(message):
                operation, path = message.split(" ", 1)
                if operation == "exists":
                    return 1
                if operation == "empty" and operation == allowed:
                    Path(path).touch(exist_ok=False)
                return int(operation == allowed)

            with patch.object(verify, "session", return_value=nullcontext(request)), \
                    patch.object(verify, "peer", return_value=[peer_result]), \
                    patch.object(verify, "ProcessPoolExecutor", ThreadPoolExecutor), \
                    patch("builtins.print"):
                return verify.file_checks([self.root, self.root / "state"], None, True, False)

        (self.root / "state").mkdir()
        self.assertTrue(check(None))
        self.assertFalse(check("list"))
        self.assertFalse(check("empty"))
        self.assertFalse(check(None, peer_result=3))

    def test_missing_evidence_cannot_override_a_failure_or_pass(self):
        self.assertEqual(0, verify.verdict([True, True]))
        self.assertEqual(2, verify.verdict([True, None]))
        self.assertEqual(1, verify.verdict([True, False, None]))
        self.assertEqual(2, verify.verdict([]))

    def test_default_requires_both_loopbacks_and_never_contacts_aliases(self):
        for outcome, code in ((True, 0), (None, 2), (False, 1)):
            results = []
            with patch.object(verify, "network_checks", return_value=outcome) as check, patch("builtins.print"):
                verify.network_trials(results, ["ordinary", "sandbox"])
            check.assert_called_once_with(["ordinary", "sandbox"])
            self.assertEqual(code, verify.verdict(results))
        results = []
        with patch.object(verify, "network_checks", side_effect=[True, None]), patch("builtins.print"):
            verify.network_trials(results, ["ordinary", "sandbox"], with_aliases=True)
        self.assertEqual(2, verify.verdict(results))

    def test_container_marker_capability_is_observed_before_cleanup(self):
        def request(message):
            action, name = message.split(" ", 1)
            Path(name).touch(exist_ok=False)
            return 1 if action == "empty" else 2

        with patch.object(verify, "session", return_value=nullcontext(request)), \
                patch.object(verify, "peer", return_value=[3, 3, 3]) as peer, \
                patch.object(verify, "ProcessPoolExecutor", ThreadPoolExecutor), patch("builtins.print"):
            self.assertIsNone(verify.file_checks([self.root], None, True, False, shared=True))
        self.assertEqual(2, peer.call_count)
        self.assertEqual([], list(self.root.iterdir()))

    def test_unavailable_container_observation_does_not_hide_missing_required_checks_or_errors(self):
        with patch("builtins.print"):
            results = [True]
            verify.run_group(results, "自有容器", lambda: verify.container_checks(self.root / "absent", []),
                             optional=True)
            self.assertEqual(0, verify.verdict(results))
            verify.run_group(results, "回环", lambda: None)
            self.assertEqual(2, verify.verdict(results))
            verify.run_group(results, "回收", lambda: False, optional=True)
            self.assertEqual(1, verify.verdict(results))

    def test_cleanup_failure_is_independent_of_missing_container_permission(self):
        container = self.root / "container"
        (container / "Data").mkdir(parents=True)
        with self.assertRaisesRegex(RuntimeError, "回收"):
            with verify.container_scratch(container) as scratch:
                existing = scratch / "unexpected"
                existing.write_bytes(b"existing")
        self.assertEqual(b"existing", existing.read_bytes())
