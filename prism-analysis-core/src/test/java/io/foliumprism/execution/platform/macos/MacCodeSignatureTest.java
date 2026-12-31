package io.foliumprism.execution.platform.macos;

import com.sun.jna.platform.mac.CoreFoundation.CFTypeRef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class MacCodeSignatureTest {

    private static final String HASH = "0123456789abcdef0123456789abcdef01234567";
    private static final String IDENTIFIER = "io.foliumprism.worker";
    private static final String SANDBOX = "<key>com.apple.security.app-sandbox</key><true/>";

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0123456789ABCDEF0123456789ABCDEF01234567", HASH + "0", HASH + "\" or always", "abc"})
    void rejectsUntrustedRequirementFragments(String hash) {
        IOException failure = assertThrows(IOException.class,
                () -> MacCodeSignature.verifyProcess(ProcessHandle.current().pid(), hash));
        assertNull(failure.getCause());
    }

    @Test
    void refusesPidTruncation() {
        assertThrows(IOException.class, () -> MacCodeSignature.verifyProcess(0, HASH));
        assertThrows(IOException.class, () -> MacCodeSignature.verifyProcess(Long.MAX_VALUE, HASH));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void compilesRequirementAndRecognizesTheCurrentJvmWithoutAcceptingItAsWorker() throws Exception {
        long pid = ProcessHandle.current().pid();
        CFTypeRef requirement = MacCodeSignature.requirement(HASH);
        requirement.release();
        CFTypeRef guest = MacCodeSignature.guest((int) pid);
        guest.release();
        IOException failure = assertThrows(IOException.class, () -> MacCodeSignature.verifyProcess(pid, HASH));
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains(HASH));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void refusesUnsignedBundleWithoutLeakingLocation(@TempDir Path root) throws Exception {
        Path bundle = Files.createDirectory(root.resolve("SyntheticPrivate.app"));
        IOException failure = assertThrows(IOException.class, () -> MacCodeSignature.verifyBundle(bundle, HASH));
        assertNull(failure.getCause());
        assertFalse(failure.getMessage().contains("SyntheticPrivate"));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void acceptsOnlyPinnedLocalBuild(@TempDir Path root) throws Exception {
        Path app = root.resolve("FoliumPrismWorker.app");
        String hash = signFixture(app, IDENTIFIER, SANDBOX);
        MacCodeSignature.verifyBundle(app, hash);
        Files.writeString(app.resolve("Contents/Resources/worker/lib/worker.jar"), "new");
        String changed = sign(app, SANDBOX);
        assertNotEquals(hash, changed);
        MacCodeSignature.verifyBundle(app, changed);
        assertThrows(IOException.class, () -> MacCodeSignature.verifyBundle(app, hash));
    }

    @ParameterizedTest
    @EnabledOnOs(OS.MAC)
    @ValueSource(strings = {"", "<key>com.apple.security.app-sandbox</key><false/>",
            "<key>com.apple.security.app-sandbox</key><string>true</string>",
            SANDBOX + "<key>com.apple.security.network.client</key><true/>"})
    void refusesChangedSandboxEvenWithMatchingHash(String grants, @TempDir Path root) throws Exception {
        Path app = root.resolve("FoliumPrismWorker.app");
        String hash = signFixture(app, IDENTIFIER, grants);
        assertThrows(IOException.class, () -> MacCodeSignature.verifyBundle(app, hash));
    }

    @Test
    @EnabledOnOs(OS.MAC)
    void refusesDifferentIdentifierEvenWithMatchingHash(@TempDir Path root) throws Exception {
        Path app = root.resolve("FoliumPrismWorker.app");
        String hash = signFixture(app, "io.example.worker", SANDBOX);
        assertThrows(IOException.class, () -> MacCodeSignature.verifyBundle(app, hash));
    }

    @ParameterizedTest
    @EnabledOnOs(OS.MAC)
    @ValueSource(strings = {"MacOS/FoliumPrismWorker", "Resources/worker/lib/worker.jar",
            "Runtime/Contents/Home/lib/modules"})
    void refusesReplacedProgramOrDependency(String file, @TempDir Path root) throws Exception {
        Path app = root.resolve("FoliumPrismWorker.app");
        String hash = signFixture(app, IDENTIFIER, SANDBOX);
        MacCodeSignature.verifyBundle(app, hash);
        Files.writeString(app.resolve("Contents").resolve(file), "bad");
        assertThrows(IOException.class, () -> MacCodeSignature.verifyBundle(app, hash));
    }

    /**
     * 仅在临时目录签名 JDK 启动器的副本，不执行应用
     */
    private static String signFixture(Path app, String identifier, String entitlements) throws Exception {
        Path contents = app.resolve("Contents");
        Path programs = Files.createDirectories(contents.resolve("MacOS"));
        Files.copy(Path.of(System.getProperty("java.home"), "bin", "java"), programs.resolve("FoliumPrismWorker"));
        Files.writeString(contents.resolve("Info.plist"), """
                <plist version="1.0"><dict>
                    <key>CFBundleExecutable</key><string>FoliumPrismWorker</string>
                    <key>CFBundleIdentifier</key><string>%s</string>
                    <key>CFBundlePackageType</key><string>APPL</string>
                    <key>CFBundleVersion</key><string>1</string>
                </dict></plist>
                """.formatted(identifier));
        Path libraries = Files.createDirectories(contents.resolve("Resources/worker/lib"));
        Path runtime = Files.createDirectories(contents.resolve("Runtime/Contents/Home/lib"));
        Files.writeString(libraries.resolve("worker.jar"), "app");
        Files.writeString(runtime.resolve("modules"), "jdk");
        return sign(app, entitlements);
    }

    /**
     * 构造样例时用系统工具记录本次构建的测试基准，校验时只传入指定的基准
     */
    private static String sign(Path app, String entitlements) throws Exception {
        Path grants = Files.writeString(app.resolveSibling("Sandbox.entitlements"),
                "<plist version=\"1.0\"><dict>" + entitlements + "</dict></plist>");
        codesign("--force", "--timestamp=none", "--sign", "-", "--entitlements", grants.toString(), app.toString());
        String details = codesign("-dvvv", app.toString());
        Matcher match = Pattern.compile("(?m)^CDHash=([0-9a-f]{40})$").matcher(details);
        assertTrue(match.find());
        return match.group(1);
    }

    private static String codesign(String... arguments) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("/usr/bin/codesign").redirectErrorStream(true);
        builder.command().addAll(List.of(arguments));
        builder.environment().clear();
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            return new String(process.getInputStream().readAllBytes(), UTF_8);
        } finally {
            process.destroyForcibly();
        }
    }
}
