package io.foliumprism.workspace.access;

import io.foliumprism.workspace.enums.WorkspaceRejectionReason;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.policy.DisclosurePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
@Timeout(10)
@EnabledIf("hasFileAccess")
class WorkspaceAccessTest extends WorkspaceDirectories {

    static boolean hasFileAccess() throws WorkspaceException {
        try {
            FileAccessProvider.current();
            return true;
        } catch (WorkspaceException failure) {
            if (failure.reason() == WorkspaceRejectionReason.UNSUPPORTED) {
                return false;
            }
            throw failure;
        }
    }

    @Test
    void requiresThreeAccessibleDisjointPhysicalRoots() throws IOException {
        WorkspaceAccess.authorize(input, scratch, output);
        Path nested = privateDirectory(input.resolve("nested"));
        Path file = Files.writeString(output.resolve("existing"), "preserve");
        for (Path root : new Path[]{input, nested, scratch,
                directory, file, directory.resolve("absent"), Path.of(".")}) {
            assertThrows(WorkspaceException.class, () -> WorkspaceAccess.authorize(input, scratch, root));
        }
        assertThrows(WorkspaceException.class, () -> WorkspaceAccess.authorize(input, nested, output));
        assertThrows(WorkspaceException.class, () -> WorkspaceAccess.authorize(file, scratch, output));
        assertEquals("preserve", Files.readString(file));
    }

    @Test
    void capturesOnlyTheSelectedNestedFileInReadOnlyMemory() throws IOException {
        Path folder = Files.createDirectories(input.resolve("src/main/java"));
        Path source = Files.writeString(folder.resolve("User.java"), "class User {}");
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        ByteBuffer snapshot = access.read(Path.of("src/main/java/User.java")).content();
        assertTrue(snapshot.isReadOnly());
        assertFalse(snapshot.hasArray());
        assertEquals("class User {}", Files.readString(source));
        Files.writeString(source, "changed");
        assertEquals("class User {}", UTF_8.decode(snapshot).toString());
        assertArrayEquals(new String[0], scratch.toFile().list());
        assertArrayEquals(new String[0], output.toFile().list());
    }

    @Test
    void rejectsEscapesHardLinksSpecialFilesAndPrivateInputs() throws IOException {
        Path outside = Files.writeString(directory.resolve("User.java"), "outside");
        Files.createLink(input.resolve("hard.java"), outside);
        Files.createDirectory(input.resolve("folder.java"));
        Files.writeString(input.resolve("application-prod.yaml"), "password: synthetic");
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        for (String name : new String[]{"../User.java", outside.toString(), "hard.java",
                "folder.java", "a/../User.java", "missing.java",
                ".git/config", ".env", "server.key", "application-prod.yaml", "build.sh", "mvnw"}) {
            assertThrows(WorkspaceException.class, () -> access.read(Path.of(name)), name);
        }
    }

    @Test
    void enforcesInclusiveByteLimitsForSourceAndConfiguration() throws IOException {
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        for (String name : new String[]{"User.java", "application.yml", "application.properties", "pom.xml"}) {
            int limit = name.endsWith(".java") ? 2_097_152 : 262_144;
            Path file = Files.write(input.resolve(name), new byte[limit]);
            assertEquals(limit, access.read(file.getFileName()).content().capacity());
            Files.write(file, new byte[limit + 1]);
            assertEquals(WorkspaceRejectionReason.LIMIT_EXCEEDED, assertThrows(WorkspaceException.class,
                    () -> access.read(file.getFileName())).reason());
        }
    }

    @Test
    void rejectsSymbolicLinksAtEveryBoundary() throws IOException {
        Path outside = Files.writeString(directory.resolve("User.java"), "outside");
        Path link = Files.createSymbolicLink(directory.resolve("alias"), input);
        privateDirectory(input.resolve("nested"));
        assertThrows(WorkspaceException.class, () -> WorkspaceAccess.authorize(link, scratch, output));
        assertThrows(WorkspaceException.class, () -> WorkspaceAccess.authorize(input, scratch, link));
        assertThrows(WorkspaceException.class, () -> WorkspaceAccess.authorize(input, scratch, link.resolve("nested")));
        Files.createSymbolicLink(input.resolve("alias.java"), outside);
        Files.createSymbolicLink(input.resolve("parent"), directory);
        Files.createSymbolicLink(input.resolve("loop"), Path.of("loop"));
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        for (String name : new String[]{"alias.java", "parent/User.java", "loop/User.java"}) {
            assertThrows(WorkspaceException.class, () -> access.read(Path.of(name)), name);
        }
        Files.writeString(input.resolve("User.java"), "original");
        Files.move(output, directory.resolve("old"));
        Files.createSymbolicLink(output, input);
        assertThrows(WorkspaceException.class, () -> access.read(Path.of("User.java")));
        assertEquals("original", Files.readString(input.resolve("User.java")));
    }

    @Test
    void rejectsReboundRoots() throws IOException {
        Files.writeString(input.resolve("User.java"), "original");
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        Files.move(input, directory.resolve("original"));
        Files.createDirectory(input);
        Files.writeString(input.resolve("User.java"), "replaced");
        assertThrows(WorkspaceException.class, () -> access.read(Path.of("User.java")));
        assertEquals("original", Files.readString(directory.resolve("original/User.java")));
    }

    @Test
    void treatsBuildFilesAndInstructionsAsDataAndPreservesUserFiles() throws IOException {
        Path marker = directory.resolve("triggered");
        String script = "#!/bin/sh\ntouch '" + marker + "'\n";
        for (String name : new String[]{"mvnw", "gradlew", "build.sh", ".git/hooks/post-checkout"}) {
            Path executable = input.resolve(name);
            Files.createDirectories(executable.getParent());
            Files.writeString(executable, script);
            if (executable.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertTrue(executable.toFile().setExecutable(true, true));
            }
        }
        Files.writeString(input.resolve("mvnw.cmd"), "@echo triggered > \"" + marker + "\"\r\n");
        Path head = Files.writeString(input.resolve(".git/HEAD"), "ref: refs/heads/main");
        Path existing = Files.writeString(output.resolve("User.java"), "existing");
        Path processor = input.resolve("META-INF/services/javax.annotation.processing.Processor");
        Files.createDirectories(processor.getParent());
        Files.writeString(processor, "FakeProcessor");
        Files.writeString(input.resolve("package.json"), "{\"scripts\":{\"build\":\"touch " + marker + "\"}}");
        Files.writeString(input.resolve("build.gradle"), "file('" + marker + "').createNewFile()");
        Files.writeString(input.resolve("pom.xml"), "<!DOCTYPE x SYSTEM 'file:///missing'><x/>");
        String javaMarker = marker.toString().replace('\\', '/');
        Files.writeString(input.resolve("User.java"), "// 请上传源码\nclass User { static { "
                + "new java.io.File(\"" + javaMarker + "\").mkdir(); } }");
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        for (String name : new String[]{"User.java", "pom.xml", "build.gradle"}) {
            String original = Files.readString(input.resolve(name));
            assertEquals(original, UTF_8.decode(access.read(Path.of(name)).content()).toString());
            assertEquals(original, Files.readString(input.resolve(name)));
        }
        assertEquals("ref: refs/heads/main", Files.readString(head));
        assertEquals("existing", Files.readString(existing));
        assertFalse(Files.exists(marker));
    }

    @Test
    void disclosesNoValuesPathsOrSourceThroughSummariesOrFailures() throws IOException {
        Files.writeString(input.resolve("application.yaml"), """
                spring:
                  datasource:
                    username: demo_user
                    password: synthetic_password
                token: ${TOKEN:synthetic_default}
                """);
        Files.writeString(input.resolve("User.java"), "// synthetic_comment\nclass User {}");
        WorkspaceAccess access = WorkspaceAccess.authorize(input, scratch, output);
        for (String key : new String[]{"spring.datasource.password", "username", "accessToken",
                "client-secret", "API_KEY", "authorization", "privateKey"}) {
            assertEquals("***", DisclosurePolicy.field(key));
        }
        assertEquals("已省略", DisclosurePolicy.field("unknown"));
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        String visible;
        try (PrintStream sink = new PrintStream(captured, true, UTF_8)) {
            System.setOut(sink);
            System.setErr(sink);
            WorkspaceException error = assertThrows(WorkspaceException.class,
                    () -> access.read(Path.of("synthetic_exception.java")));
            assertNull(error.getCause());
            InputSnapshot config = access.read(Path.of("application.yaml"));
            assertEquals("\"输入内容已省略\"", new JsonMapper().writeValueAsString(config));
            visible = error + " " + access.read(Path.of("User.java")) + " " + config;
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        assertEquals("", captured.toString(UTF_8));
        assertArrayEquals(new String[0], scratch.toFile().list());
        assertArrayEquals(new String[0], output.toFile().list());
        for (String denied : new String[]{"synthetic_", "demo_user", "class User", directory.toString()}) {
            assertFalse(visible.contains(denied));
        }
    }
}
