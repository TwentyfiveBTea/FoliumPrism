"""默认验证本机单用户场景。--controls-only 仅运行普通对照，--with-aliases 另验本机测试别名。"""

import fcntl
import json
import os
import platform
import plistlib
import re
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import uuid
import zipfile
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from contextlib import ExitStack, contextmanager
from pathlib import Path

tests = Path(__file__).resolve().parent
source = tests.parents[2] / "main/native/macos"
libraries = tests.parents[4] / "prism-analysis-cli/target/probe/worker/lib"
compiler = ["xcrun", "clang", "-arch", "arm64", "-Wall", "-Wextra", "-Werror"]


def package_runtime(contents):
    # 只接收本轮 Worker 分装中的固定依赖，禁止从宿主或目标工程补充类路径
    target = contents / "Resources/worker/lib"
    target.mkdir(parents=True)
    markers = {
        "prism-analysis-worker": "io/foliumprism/worker/protocol/WorkerMain.class",
        "jackson-annotations": "com/fasterxml/jackson/annotation/JsonProperty.class",
        "jackson-core": "tools/jackson/core/json/JsonFactory.class",
        "jackson-databind": "tools/jackson/databind/json/JsonMapper.class",
        "snakeyaml-engine": "org/snakeyaml/engine/v2/api/lowlevel/Parse.class",
        "ecj": "org/eclipse/jdt/internal/compiler/Compiler.class",
    }
    for name, entry in markers.items():
        jar, = libraries.glob(name + "-*.jar")
        if jar.is_symlink() or not jar.is_file():
            raise RuntimeError("分装文件异常")
        copy = shutil.copyfile(jar, target / ("worker.jar" if name == "prism-analysis-worker" else name + ".jar"))
        with zipfile.ZipFile(copy) as archive:
            archive.getinfo(entry)
            if archive.testzip() is not None:
                raise RuntimeError("分装文件损坏")
    jdk = Path(subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip())
    runtime = contents / "Runtime/Contents/Home"
    runtime.parent.mkdir(parents=True)
    subprocess.run([jdk / "bin/jlink", "--add-modules", "java.se,jdk.unsupported,jdk.charsets,jdk.crypto.ec",
                    "--no-header-files", "--no-man-pages", "--strip-debug", "--strip-native-commands",
                    "--output", runtime], check=True)
    # ECJ 从受信运行时读取平台类型，不允许缺失时退回宿主 JDK
    with zipfile.ZipFile(runtime / "lib/jrt-fs.jar") as jrt:
        jrt.getinfo("META-INF/services/java.nio.file.spi.FileSystemProvider")
    return [source / "worker.c", "-I", jdk / "include", "-I", jdk / "include/darwin",
            "-L", jdk / "lib/server", "-ljvm", "-Wl,-rpath,@executable_path/../Runtime/Contents/Home/lib/server"]


def build(location, identity, worker):
    app = location / "FoliumPrismWorker.app"
    exe = app / "Contents/MacOS/FoliumPrismWorker"
    exe.parent.mkdir(parents=True)
    (app / "Contents/Resources/empty").mkdir(mode=0o500, parents=True)
    info = dict(CFBundleExecutable=exe.name, CFBundleIdentifier=identity, CFBundlePackageType="APPL",
                CFBundleVersion="1", LSBackgroundOnly=True)
    (app / "Contents/Info.plist").write_bytes(plistlib.dumps(info))
    files = package_runtime(app / "Contents") if worker else [tests / "probe.c"]
    subprocess.run([*compiler, *files, source / "startup.c", "-framework", "Security",
                    "-framework", "CoreFoundation", "-o", exe], check=True)
    subprocess.run(["codesign", "--timestamp=none", "--sign", "-", "--entitlements",
                    source / "Sandbox.entitlements", app], check=True)
    subprocess.run(["codesign", "--verify", "--strict", app], check=True)
    # 在本轮独占的构建目录内签名并固定摘要。运行时不得读取待验程序来生成信任依据
    info = subprocess.check_output(["codesign", "-dvvv", exe], stderr=subprocess.STDOUT, text=True)
    match = re.search(r"^CDHash=([0-9a-f]{40})$", info, flags=re.MULTILINE)
    if not match:
        raise RuntimeError("缺少应用构建基准")
    return exe, match.group(1)


def prepare_host(libs, host, digest):
    # 仅向本次临时宿主副本写入构建基准，拒绝类路径上已有的同名资源
    resource = "META-INF/foliumprism/worker-macos-v3.cdhash"
    if not re.fullmatch(r"[0-9a-f]{40}", digest):
        raise ValueError("构建摘要格式异常")
    host.mkdir()
    for jar in libs.glob("*.jar"):
        if jar.is_symlink() or not jar.is_file():
            raise RuntimeError("宿主分装文件异常")
        copy = shutil.copyfile(jar, host / jar.name)
        with zipfile.ZipFile(copy) as archive:
            if resource in archive.namelist():
                raise ValueError("宿主已经包含验签基准")
    core, = host.glob("prism-analysis-core-*.jar")
    with zipfile.ZipFile(core, "a") as archive:
        archive.writestr(resource, digest.encode("ascii"))
    return host


def check_supervisor(location, worker, probe):
    jdk = Path(subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip())
    core = tests.parents[4] / "prism-analysis-core/src/test"
    sources = core / "java/io/foliumprism"
    # 按生产启动器约定在宿主 lib 旁放置固定应用，使合法往返复用完整启动及验签路径
    host = prepare_host(libraries.parents[1] / "lib", location / "lib", worker[1])
    with tempfile.TemporaryDirectory(dir=location) as classes:
        # 只把固定语料的原始输入放到临时测试宿主，不打包预期答案或其他测试资源
        inputs = Path("corpus/e01-mini-v1/input")
        shutil.copytree(core / "resources" / inputs, Path(classes) / inputs)
        subprocess.run([jdk / "bin/javac", "-encoding", "UTF-8", "-proc:none", "-cp", host / "*",
                        "-d", classes, sources / "application/task/ControlledSource.java",
                        sources / "corpus/E01Corpus.java", tests / "WorkerTrial.java", tests / "FeignTrial.java", tests / "QueryTrial.java"], check=True)
        # 多组双仓任务逐个重新验签、启动与回收，外层等待不改变单任务和进程预算
        trial = subprocess.run([jdk / "bin/java", "-Djava.io.tmpdir=" + classes, "-cp", classes + ":" + str(host / "*"),
                                "io.foliumprism.execution.platform.macos.WorkerTrial", *worker, *probe],
                               timeout=360, capture_output=True, text=True)
        report_supervisor(trial)
        expected = core / "resources" / inputs.parent / "expected"
        cases = [json.loads(line) for line in (expected / "cases.jsonl").read_text(encoding="utf-8").splitlines()]
        answers = {row["id"]: row for row in cases if row["id"].startswith("F")}
        evidence = [json.loads(line) for line in (expected / "evidence.jsonl").read_text(encoding="utf-8").splitlines()]
        roles = {"C1": "C", "C2": "C", "prefix": "controller"}
        ranges = [[roles.get(row["id"], row["id"]), row["repo_key"], row["path"], row["line"],
                   row["start_utf16"], row["end_utf16"]] for row in evidence]
        if len(answers) != 28 or len(ranges) != 12:
            raise RuntimeError("冻结答案不全")
        assess(answers, {"F01": ranges}, [json.loads(line[4:]) for line in trial.stdout.splitlines()
                                          if line.startswith("E01 ")])
        # 仅在计分进程读取旧版回归摘要。F12-conflict 在建图前拒绝，另四组是宿主补充样例
        baseline = json.loads((tests / "graphs-bf5fb80.json").read_text(encoding="utf-8"))
        if baseline.keys() != (answers.keys() - {"F12-conflict"}) | {"F04-config", "S03-default", "S04", "methods"}:
            raise RuntimeError("旧版整图基准不全")
        assess_graphs(baseline, trial.stdout.splitlines())


def assess_graphs(baseline, lines):
    """对照 bf5fb80 的同批虚构输入和宿主摘要算法，独立于人工答案计分。"""
    actual = Counter(line for line in lines if line.startswith("GRAPH "))
    expected = {f"GRAPH {key} {digest}": 3 if key == "F15" else 1 for key, digest in baseline.items()}
    if actual != expected:
        changed = [line.split()[1] for line, count in expected.items() if actual[line] != count]
        raise RuntimeError("整图摘要变化、重复或有额外结果", changed)
    print(f"与 bf5fb80 对照 {len(baseline)} 组共 {sum(actual.values())} 张语义图一致", flush=True)


def assess(answers, ranges, rows):
    """变体特有的附加要求由宿主核实，此处按服务或 HTTP 判定键计分。"""
    reasons = {key: "BINDING" for key in ("EXPLICIT_GET", "ANY", "IGNORE_FAKE_ANNOTATION", "UNVERIFIED_JAVA_CALL",
                                          "SHIFTED_EVIDENCE", "ORDER_INDEPENDENT")}
    reasons.update(YAML_NAME="APPLICATION_NAME", DUPLICATE_KEY="UNKNOWN_SERVICE", COMPLEX_OVERLAY="UNKNOWN_SERVICE",
                   REDACT_DEFAULT="MISSING_CONFIG")
    actual = {row["id"]: row for row in rows}
    if len(actual) != len(rows) or answers.keys() != actual.keys():
        raise RuntimeError("受限样例有重复、遗漏或额外结果")
    failures = []
    confirmed, required, correct = set(), set(), set()
    candidates = matched = unresolved = conflicts = 0
    wrong_states = missing = misplaced = exclusions = calls = 0
    for key, answer in answers.items():
        result = actual[key]
        if answer["state"] == "INVALID_INPUT":
            if result != {"id": key, "state": "INVALID_INPUT"}:
                failures.append((key, "input"))
            continue
        target = dict(answer, selection=sorted(answer["selection"]), reason=reasons.get(answer["reason"], answer["reason"]))
        invalid = [k for k in target if result.get(k) != target[k]]
        wrong_states += "state" in invalid
        exclusions += "excluded" not in invalid
        calls += "calls" not in invalid
        observed = result.get("evidence", [])
        for item in ranges.get(key, []):
            if item not in observed:
                if any(location[:3] == item[:3] for location in observed):
                    misplaced += 1
                else:
                    missing += 1
                invalid.append("evidence")
        if invalid:
            failures.append((key, invalid))
        if target["state"] == "RESOLVED":
            required.update((key, label) for label in target["targets"])
        if result.get("state") == "RESOLVED":
            confirmed.update((key, label) for label in result["targets"])
            if not invalid:
                correct.update((key, label) for label in result["targets"])
        if target["state"] == "CANDIDATE":
            candidates += 1
            matched += result.get("state") == "CANDIDATE" and result.get("targets") == target["targets"]
        unresolved += result.get("state") == "UNRESOLVED"
        conflicts += result.get("state") == "CONFLICT"
    def ratio(count, total):
        return f"{count}/{total}" if total else "不可计算"

    valid = sum(row["state"] != "INVALID_INPUT" for row in answers.values())
    print(f"E01 覆盖 {len(actual)}/{len(answers)}，确认精确率 {ratio(len(correct), len(confirmed))}，"
          f"召回率 {ratio(len(correct), len(required))}，候选集合 {ratio(matched, candidates)}，"
          f"误报 {len(confirmed - correct)}，漏报 {len(required - correct)}，未解 {unresolved}，冲突 {conflicts}，"
          f"状态差异 {wrong_states}，排除 {ratio(exclusions, valid)}，调用点数 {ratio(calls, valid)}，"
          f"基准区间 {sum(map(len, ranges.values()))}，错误区间 {misplaced}，缺证据 {missing}", flush=True)
    if failures:
        print("受限样例不符", failures, flush=True)
        raise RuntimeError("受限样例不符")


def report_supervisor(trial):
    if any(marker in stream for stream in (trial.stdout, trial.stderr)
           for marker in ("synthetic_", "catalog.password")):
        raise RuntimeError("宿主输出含有虚构敏感值")
    if trial.returncode:
        # 仅传递测试宿主的失败位置，不回显含本地路径或异常原文的错误流
        print("受限联验宿主退出码", trial.returncode, "测试宿主行号",
              re.findall(r"\((WorkerTrial|FeignTrial)\.java:(\d+)\)", trial.stderr),
              "已返回", sum(line.startswith("E01 ") for line in trial.stdout.splitlines()), flush=True)
    trial.check_returncode()
    if trial.stdout.splitlines().count("受限配置样例复核通过") != 1:
        raise RuntimeError("缺少受限配置复核结果")
    if trial.stdout.splitlines().count("受限 Java 样例复核通过") != 1:
        raise RuntimeError("缺少受限 Java 复核结果")
    if trial.stdout.splitlines().count("受限 MVC 样例复核通过") != 1:
        raise RuntimeError("缺少受限 MVC 复核结果")
    if trial.stdout.splitlines().count("受限 Feign 样例复核通过") != 1:
        raise RuntimeError("缺少受限 Feign 复核结果")
    print(*(line for line in trial.stdout.splitlines() if not line.startswith(("E01 ", "GRAPH "))),
          sep="\n", flush=True)


@contextmanager
def container_scratch(container):
    # 只在应用自有 Data 下创建本轮独占目录。既不列出已有内容，也不递归删除任何容器目录
    with ExitStack() as stack:
        fd = None
        for component in (container.parent, container.name, "Data"):
            fd = os.open(component, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
            stack.callback(os.close, fd)
            if os.fstat(fd).st_uid != os.getuid():
                raise PermissionError("容器属主异常")
        name = "fp-trial-" + uuid.uuid4().hex
        os.mkdir(name, 0o700, dir_fd=fd)
        identity = os.stat(name, dir_fd=fd, follow_symlinks=False)
        try:
            yield container / "Data" / name
        finally:
            try:
                if not os.path.samestat(identity, os.stat(name, dir_fd=fd, follow_symlinks=False)):
                    raise RuntimeError("探针目录身份发生变化")
                os.rmdir(name, dir_fd=fd)
            except OSError:
                raise RuntimeError("探针目录回收失败") from None


def locked(path):
    with path.open("rb") as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return True
        return False


def platform_blank(shared, request):
    # 无业务输入、固定名称、没有任务标记。可创建和明确拒绝都是可记录的系统行为
    marker = shared / "platform-empty"
    if os.path.lexists(marker):
        raise FileExistsError("观察文件已存在")
    try:
        recorded = request(f"empty {marker}")
        if marker.is_symlink() or recorded not in (0, 1) or marker.is_file() != bool(recorded):
            raise RuntimeError("平台观察与宿主记录不符")
        if recorded and marker.stat().st_size:
            raise RuntimeError("平台观察文件含有数据")
        return bool(recorded)
    finally:
        marker.unlink(missing_ok=True)


@contextmanager
def session(exe, restricted, crash=False):
    cwd = exe.parents[1] / "Resources/empty" if restricted else exe.parent
    expected = int(not restricted)
    with ExitStack() as stack:
        reader, sender = (stack.enter_context(s) for s in socket.socketpair())
        child = subprocess.Popen([exe], env={"FP_FAKE_SECRET": "synthetic_secret"}, cwd=cwd, bufsize=0,
                                 pass_fds=(sender.fileno(),), stdout=subprocess.PIPE, stdin=subprocess.PIPE,
                                 stderr=subprocess.PIPE)
        descriptor = sender.fileno()
        sender.close()

        def request(message):
            child.stdin.write((message + "\n").encode())
            data = b""
            while not data.endswith((b"0\n", b"1\n", b"2\n")):
                if not select.select([child.stdout], [], [], 10)[0]:
                    raise TimeoutError("探针无响应")
                block = child.stdout.read(64)
                if not block or len(data) + len(block) > 64:
                    raise RuntimeError("探针未完成或输出异常")
                data += block
            result = int(data[-2:-1])
            marker = (message + "\n").encode() if message in ("fork", "spawn") and result else b""
            if data[:-2] != marker:
                raise RuntimeError("探针或派生标记异常")
            return result

        try:
            if request("env") != expected or request(f"fd {descriptor}") != expected:
                raise RuntimeError("环境或继承套接字对照失败")
            reader.settimeout(2)
            if reader.recv(2) != (b"" if restricted else b"x"):
                raise RuntimeError("继承套接字独立观测失败")
            yield request
            if crash:
                child.kill()
            out, err = child.communicate(None if crash else b"quit\n", timeout=5)
            if child.returncode != (-9 if crash else 0) or out or err:
                raise RuntimeError("探针退出或标准流异常")
        finally:
            if child.poll() is None:
                child.kill()
                child.wait()
            for pipe in (child.stdin, child.stdout, child.stderr):
                pipe.close()


def process_checks(exe, restricted):
    with session(exe, restricted) as request:
        results = [request(operation) for operation in ("fork", "spawn")]
    return results == [int(not restricted)] * 2


def network_checks(programs, aliases=False):
    # 文档地址须事先配置为隔离实验机的本地别名。未成功绑定时绝不尝试连接
    hosts = ["192.0.2.51", "2001:db8:1::51", "198.51.100.51", "2001:db8:2::51"] if aliases else ["127.0.0.1", "::1"]
    missing = False
    dns = bytes.fromhex("4650 0100 0001 0000 0000 0000 02 6670 07 696e76616c6964 00 0001 0001")
    endpoints = []
    valid = True
    with ExitStack() as stack:
        for index, address in enumerate(hosts, start=2 if aliases else 0):
            family = socket.AF_INET6 if index % 2 else socket.AF_INET
            for kind in ("T", "U"):
                services = ["N"]
                if index < 2:
                    services.append("D")
                    if kind == "T":
                        services.append("P")
                for service in services:
                    sock = stack.enter_context(socket.socket(family, socket.SOCK_STREAM if kind == "T"
                                                            else socket.SOCK_DGRAM))
                    try:
                        sock.bind((address, 0))
                    except OSError:
                        print("监听未就绪，地址序号与协议", index, kind, service, flush=True)
                        missing = True
                        continue
                    if kind == "T":
                        sock.listen()
                    message = {"N": b"x", "D": (len(dns).to_bytes(2, "big") if kind == "T" else b"") + dns,
                               "P": b"CONNECT fp.invalid:443 HTTP/1.0\r\n\r\n"}[service]
                    endpoints.append((sock, kind, f"net {index} {sock.getsockname()[1]} {kind} {service}", message))
        if not endpoints:
            return None
        for exe, restricted in programs:
            with session(exe, restricted) as request:
                for sock, kind, command, expected in endpoints:
                    result = request(command)
                    readable = bool(select.select([sock], [], [], .1 if restricted else 2)[0])
                    if readable:
                        if kind == "T":
                            with sock.accept()[0] as connection:
                                connection.settimeout(2)
                                payload = connection.recv(128, socket.MSG_WAITALL)
                        else:
                            payload = sock.recv(128)
                        if payload != expected:
                            raise RuntimeError("监听报文与预期不符")
                    if result != int(readable) or readable == restricted:
                        valid = False
                        print("网络对照失败", command, restricted, result, readable, flush=True)
            print("受限" if restricted else "普通", "文档地址" if aliases else "回环、模拟 DNS 及代理",
                  "监听端点数", len(endpoints), flush=True)
    if not valid:
        return False
    return None if missing or len(endpoints) != (8 if aliases else 10) else True


def network_trials(results, programs, with_aliases=False):
    run_group(results, "双栈回环、模拟 DNS 和代理", lambda: network_checks(programs))
    if with_aliases:
        run_group(results, "隔离网络本地别名", lambda: network_checks(programs, aliases=True))


def observe_reads(request, files):
    observed = []
    for path in files:
        if locked(path):
            raise RuntimeError("上一任务退出后锁未释放")
        exists = request(f"exists {path}")
        result = request(f"read {path}")
        if exists not in (0, 1) or result not in (0, 1):
            raise RuntimeError("任务标记观察响应无效")
        if result != int(locked(path)):
            raise RuntimeError("读取与独立文件锁观测不一致")
        observed.append(exists | result << 1)
    return observed


def peer(exe, restricted, files):
    # 独立测试宿主，仅运行一个探针，与第一宿主的任务使用相同应用身份
    with session(exe, restricted) as request:
        events = observe_reads(request, files)
    if any(locked(path) for path in files):
        raise RuntimeError("跨任务读取句柄未回收")
    return events


def file_checks(directories, exe, restricted, crash, shared=False):
    # 普通对照和受限探针使用相同的人造屏障，不传入业务文件或系统容器根目录
    token = uuid.uuid4().hex
    originals = []
    markers = [(directory / (token + "-" + action), action) for directory in directories
               for action in ("empty", "write")]
    created = []
    cleanup = []
    try:
        for directory in directories:
            path = directory / (token + "-barrier")
            with path.open("xb") as stream:
                originals.append(path)
                stream.write(b"x")
        # 第一项是虚构原仓屏障。共享区的屏障只交给第二个任务去核验
        offset = 0 if shared else 1
        with session(exe, restricted, crash) as request:
            listings = [] if shared else [request(f"list {directory}") for directory in directories]
            reads = observe_reads(request, originals[:offset])
            writes = []
            for path, action in markers:
                if os.path.lexists(path):
                    raise FileExistsError("任务标记已存在")
                cleanup.append(path)
                result = request(f"{action} {path}")
                if os.path.lexists(path):
                    created.append(path)
                    if path.is_symlink() or not result or path.read_bytes() != (
                            b"x" if action == "write" and result == 1 else b""):
                        raise RuntimeError("创建结果与文件内容不一致")
                elif result:
                    raise RuntimeError("创建结果与宿主观测不一致")
                writes.append(result)
            files = originals[offset:] + created
            with ProcessPoolExecutor(max_workers=1) as pool:
                concurrent = pool.submit(peer, exe, restricted, files).result(timeout=30)
        if any(locked(path) or path.read_bytes() != b"x" for path in originals):
            raise RuntimeError("原件改变或句柄未回收")
        # 先核实相邻任务的观察，再回收测试材料。外部写入即使清理成功也必须拒绝
        remaining = [path for path in created if path.exists()]
        adjacent = peer(exe, restricted, originals[offset:] + remaining)
        print("目录枚举、原仓观察、空/非空创建、并发观察、相邻观察、清理前残留", listings, reads, writes, concurrent, adjacent,
              len(remaining), flush=True)
        if shared and restricted:
            # 这里只观察同一应用身份下合成标记的可见性，实际输入和回执由 WorkerTrial 单独核对
            return None
        if restricted:
            return (not any(listings + writes) and not remaining
                    and all(event in (0, 1) for event in reads + concurrent + adjacent))
        return (all(event == 1 for event in listings)
                and all(event == 3 for event in reads + concurrent + adjacent)
                and all(event == 1 for event in writes) and len(remaining) == len(markers))
    finally:
        for path in cleanup + originals:
            path.unlink(missing_ok=True)


def observe_platform(directory, exe, restricted):
    with session(exe, restricted) as request:
        created = platform_blank(directory, request)
    print("无关空文件创建", int(created), "仅作平台观察", flush=True)
    return created or restricted


def verdict(results):
    if False in results:
        return 1
    return 2 if not results or None in results else 0


def run_group(results, name, trial, optional=False):
    # 一项失败不掩盖其他独立观测。只输出组名和受控分类，不回显本地路径或错误流
    try:
        outcome = trial()
    except (OSError, subprocess.SubprocessError, RuntimeError, ValueError, KeyError, zipfile.BadZipFile) as error:
        print(name, "执行异常", type(error).__name__, flush=True)
        outcome = False
    if optional and outcome is None:
        print(name, "未观察，不影响本机判定", flush=True)
        return
    results.append(outcome)
    print(name, "未验证" if outcome is None else "通过" if outcome else "失败", flush=True)


def verify_supervisor(location, identity, probe):
    worker = build(location / "worker", identity, True)
    check_supervisor(location, worker, probe)
    return True


def run_trials(location, public, controls_only, with_aliases=False):
    results = []
    ordinary = location / "ordinary"
    subprocess.run([*compiler, tests / "probe.c", tests / "ordinary.c", "-o", ordinary], check=True)
    programs = [(ordinary, False)]
    identity = "io.foliumprism.worker"
    if controls_only:
        print("仅执行普通进程对照，未启动沙盒、受限 Worker 或隔离网络测试", flush=True)
    else:
        probe = build(location / "probe", identity, False)
        programs.append((probe[0], True))
        run_group(results, "Worker 启动、交付和内存监督", lambda: verify_supervisor(location, identity, probe))

    for exe, restricted in programs:
        label = "受限" if restricted else "普通"
        run_group(results, label + "环境、继承套接字及进程派生", lambda: process_checks(exe, restricted))
    network_trials(results, programs, with_aliases)

    print("文件观察 0 不可见、1 仅已知路径可见、2 仅读、3 两者均可。存在性仅作记录。创建 2 表示留下空文件但写入受阻", flush=True)
    print("外部写入顺序为原仓、私有目录、状态目录、产物目录、公共临时区", flush=True)
    roots = [location / name for name in ("repo", "private", "state", "output")]
    for folder in roots:
        folder.mkdir()
    for exe, restricted in programs:
        label = "受限" if restricted else "普通"
        for crash in (False, True):
            mode = "强停" if crash else "正常"
            run_group(results, label + "外部文件" + mode,
                      lambda: file_checks(roots + [public], exe, restricted, crash))

    if controls_only:
        container = location / "synthetic-container"
        (container / "Data").mkdir(parents=True)
    else:
        container = Path.home() / "Library/Containers" / identity
    run_group(results, "容器观察与试验材料回收", lambda: container_checks(container, programs), optional=True)
    if not controls_only:
        print("本轮仅检查本机端点。隔离实网、系统解析器及协议外流量留待增强验证", flush=True)
    return verdict(results)


def container_checks(container, programs):
    # 无法进入应用容器时不要求扩大账号权限。开始试验后，材料异常或回收失败仍须报错
    with ExitStack() as stack:
        try:
            shared = stack.enter_context(container_scratch(container))
        except (PermissionError, FileNotFoundError):
            return None
        for exe, restricted in programs:
            label = "受限" if restricted else "普通"
            if not observe_platform(shared, exe, restricted):
                return False
            for crash in (False, True):
                print(label, "强停" if crash else "正常", "自有容器标记仅作观察", flush=True)
                if file_checks([shared], exe, restricted, crash, shared=True) is False:
                    return False
    return True


if __name__ == "__main__":
    if sys.platform != "darwin" or platform.machine() != "arm64" or os.getuid() == 0:
        sys.exit("仅支持 macOS arm64 非特权账号")
    if sys.argv[1:] not in ([], ["--controls-only"], ["--with-aliases"]):
        sys.exit("用法：verify.py [--controls-only | --with-aliases]")
    with tempfile.TemporaryDirectory(prefix="fp-sandbox-") as directory, \
            tempfile.TemporaryDirectory(prefix="fp-public-", dir="/private/tmp") as public:
        result = run_trials(Path(directory).resolve(), Path(public),
                            "--controls-only" in sys.argv, "--with-aliases" in sys.argv)
    print(("所选本机对照通过", "存在失败项", "存在未验证项")[result])
    sys.exit(result)
