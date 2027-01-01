import subprocess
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

    def test_signed_worker_packages_only_protocol_config_and_ecj_dependencies(self):
        markers = {
            "prism-analysis-worker": "io/foliumprism/worker/protocol/WorkerMain.class",
            "jackson-annotations": "com/fasterxml/jackson/annotation/JsonProperty.class",
            "jackson-core": "tools/jackson/core/json/JsonFactory.class",
            "jackson-databind": "tools/jackson/databind/json/JsonMapper.class",
            "snakeyaml-engine": "org/snakeyaml/engine/v2/api/lowlevel/Parse.class",
            "ecj": "org/eclipse/jdt/internal/compiler/Compiler.class",
        }
        for name in (*markers, "prism-analysis-core", "org.eclipse.jdt.core", "jna", "unexpected"):
            with zipfile.ZipFile(self.root / (name + "-trial.jar"), "w") as jar:
                jar.writestr(markers.get(name, "other.class"), b"")

        def jlink(command, check):
            lib = command[-1] / "lib"
            lib.mkdir(parents=True)
            with zipfile.ZipFile(lib / "jrt-fs.jar", "w") as jar:
                jar.writestr("META-INF/services/java.nio.file.spi.FileSystemProvider", b"provider")

        with patch.object(verify, "libraries", self.root), patch("subprocess.check_output", return_value="/jdk"), \
                patch("subprocess.run", side_effect=jlink) as link:
            verify.package_runtime(self.root / "app")
            packed = self.root / "app/Resources/worker/lib"
            self.assertEqual({"worker.jar", "jackson-annotations.jar", "jackson-core.jar", "jackson-databind.jar",
                              "snakeyaml-engine.jar", "ecj.jar"}, {jar.name for jar in packed.iterdir()})
            link.side_effect = None
            with self.assertRaises(FileNotFoundError):
                verify.package_runtime(self.root / "missing-jrt")
            for name, entry in markers.items():
                jar = self.root / (name + "-trial.jar")
                with zipfile.ZipFile(jar, "w"):
                    pass
                with self.subTest(name=name), self.assertRaises(KeyError):
                    verify.package_runtime(self.root / ("incomplete-" + name))
                with zipfile.ZipFile(jar, "w") as restored:
                    restored.writestr(entry, b"")
            (self.root / "ecj-trial.jar").unlink()
            with self.assertRaises(ValueError):
                verify.package_runtime(self.root / "missing")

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

    def test_supervisor_requires_config_java_and_mvc_and_never_forwards_synthetic_secrets(self):
        config = "受限配置样例复核通过\n"
        java = "受限 Java 样例复核通过\n"
        mvc = "受限 MVC 样例复核通过\n"
        feign = "受限 Feign 样例复核通过\n"
        passed = config + java + mvc + feign
        with patch("builtins.print") as report:
            for out, err in ((config + mvc + feign, ""), (java + mvc + feign, ""), (passed + java, ""),
                             (config + java + feign, ""), (passed + mvc, ""), (config + java + mvc, ""),
                             (passed + feign, ""),
                             (passed + "synthetic_secret", ""), (passed, "synthetic_source_first")):
                with self.assertRaises(RuntimeError):
                    verify.report_supervisor(subprocess.CompletedProcess([], 0, out, err))
            report.assert_not_called()
            verify.report_supervisor(subprocess.CompletedProcess([], 0, passed + "GRAPH F01 " + "ab" * 32, ""))
            report.assert_called_once()
            self.assertNotIn("GRAPH", str(report.call_args))
            with self.assertRaises(subprocess.CalledProcessError):
                verify.report_supervisor(subprocess.CompletedProcess([], 1, passed, "private path (WorkerTrial.java:51)"))
            self.assertIn("51", str(report.call_args))
            self.assertNotIn("private path", str(report.call_args))

    def test_rejects_wrong_unique_incomplete_set_wrong_reason_and_missing_source_range(self):
        row = dict(id="F02", selection=["orders", "products"], state="CANDIDATE", targets=["A", "B"],
                   excluded={"P": "METHOD"}, reason="UNKNOWN_HEADER", calls=2)
        sample = ["orders", "ProductClient.java", 7, 287, 307]
        actual = dict(row, evidence=[sample])
        with patch("builtins.print") as report:
            self.check_invalid_samples(row, sample, actual)
            verify.assess({"F02": row}, {"F02": [sample]}, [actual])
            self.assertIn("不可计算", str(report.call_args))

    def test_graph_comparison_includes_every_replay_and_rejects_missing_extra_or_changed_graphs(self):
        digest = "ab" * 32
        baseline = {"F01": digest, "F15": digest}
        replay = "GRAPH F15 " + digest
        records = ["GRAPH F01 " + digest, replay, replay, replay]
        with patch("builtins.print"):
            verify.assess_graphs(baseline, records)
            for lines in (records[1:], records[:-1], records + [replay], records + ["GRAPH unknown " + digest],
                          records[:-1] + ["GRAPH F15 " + "cd" * 32]):
                with self.assertRaises(RuntimeError):
                    verify.assess_graphs(baseline, lines)

    def check_invalid_samples(self, row, sample, actual):
        for delta in (dict(state="RESOLVED"), dict(targets=["A"]), dict(reason="OTHER"), dict(calls=1),
                      dict(excluded={}), dict(evidence=[]), dict(evidence=[sample[:-1] + [308]])):
            with self.assertRaises(RuntimeError):
                verify.assess({"F02": row}, {"F02": [sample]}, [dict(actual, **delta)])
        for rows in ([], [actual, actual]):
            with self.assertRaises(RuntimeError):
                verify.assess({"F02": row}, {}, rows)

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
