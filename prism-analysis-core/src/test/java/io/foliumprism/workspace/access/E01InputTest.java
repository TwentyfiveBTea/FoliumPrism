package io.foliumprism.workspace.access;

import io.foliumprism.api.task.TaskBudget;
import io.foliumprism.corpus.E01Corpus;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import io.foliumprism.workspace.input.FileFingerprint.Field;
import io.foliumprism.workspace.input.InputManifest;
import io.foliumprism.workspace.policy.DiscoveryPolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import static io.foliumprism.api.task.enums.ResourceLimit.FILES;
import static io.foliumprism.workspace.enums.ProjectionState.KNOWN;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIf("hasFileAccess")
class E01InputTest extends WorkspaceDirectories {

    private Path orders;
    private Path products;
    private Path yaml;
    private WorkspaceRegistry registry;
    private OutputPlan outputPlan;

    @BeforeEach
    void prepare() throws Exception {
        E01Corpus.prepare(input, "F01");
        Path fixture = input.resolve("fixture");
        orders = fixture.resolve("Order Service");
        products = fixture.resolve("Product Service");
        yaml = fixture.resolve("config/workspace.yaml");
        registry = new WorkspaceRegistry(UUID.randomUUID(), output);
        outputPlan = OutputPlan.create(directory, directory, output, scratch, Path.of("result"));
    }

    private WorkspaceDiscovery prepare(List<Path> roots, String... selection) throws WorkspaceException {
        return prepare(FileAccessProvider.current(), roots, selection);
    }

    private WorkspaceDiscovery prepare(SecureFileAccess files, List<Path> roots, String... selection)
            throws WorkspaceException {
        WorkspaceRequest request = WorkspaceRequest.create(directory, roots, roots.isEmpty() ? yaml : null,
                List.of(selection));
        Set<Path> authorized = Set.of(orders, products);
        DiscoveryPolicy grants = new DiscoveryPolicy(authorized, Set.of(), yaml, authorized);
        return WorkspaceDiscovery.prepare(request, grants, TaskBudget.defaults(), outputPlan, files);
    }

    /**
     * 人工给出 F01 公开投影，仅核对身份契约，不在宿主解析目标配置
     */
    private InputManifest projected(InputPlan plan) throws WorkspaceException {
        return plan.freeze((entries, included) -> {}, file -> {
            assertEquals("products", file.project().repoKey());
            assertEquals("src/main/resources/application.properties", file.path());
            return List.of(new Field("spring.application.name", 0, KNOWN, "products", 0, 32));
        }).manifest();
    }

    @Test
    void frozenBytesAndBindingsMatchTheIndependentAnswers() throws Exception {
        InputManifest manifest = projected(prepare(List.of()).register(registry));
        assertEquals("0f6359788f31a535e0d29304065ee0ebaf248697f9eb894d92a9b95f47e20659", manifest.scopeId());
        assertEquals(1264, manifest.bytes().length);
        try (InputStream resource = getClass().getResourceAsStream("/corpus/e01-mini-v1/expected/manifest.json")) {
            assertNotNull(resource);
            assertEquals(new String(resource.readAllBytes(), UTF_8),
                    new String(manifest.bytes(), UTF_8) + "\n");
        }
        assertEquals("40c534a49ee9dcce1a0bab083f57355155242219cdaec1b40aaecf21a9e61a82", manifest.inputId());
        Files.writeString(yaml, Files.readString(yaml).replace("  - repo_key: products\n    service_name: products\n", ""));
        InputManifest changed = projected(prepare(List.of()).register(registry));
        assertEquals(manifest.scopeId(), changed.scopeId());
        assertEquals("9538e6379a94c14476d837fcb2c32276c940648fa6aa2e7a77d04968df59406e", changed.inputId());
    }

    @Test
    void repeatInDifferentRootOrdersAndScratchLocationsKeepsEachLogicalIdentity() throws Exception {
        InputPlan first = prepare(List.of(orders, products)).register(registry);
        InputManifest expected = first.freeze((entries, included) -> {}).manifest();
        SecureFileAccess reverse = new ForwardingFileAccess() {

            @Override
            public void list(Lookup request, Identity directory, Visitor visitor) throws WorkspaceException {
                List<String> names = new ArrayList<>();
                super.list(request, directory, names::add);
                names.sort(Comparator.reverseOrder());
                for (String name : names) {
                    visitor.visit(name);
                }
            }
        };
        byte[] original = expected.bytes();
        expected.bytes()[0] = 0;
        for (int round = 0; round < 3; round++) {
            Path temp = privateDirectory(directory.resolve("temp-" + round));
            outputPlan = OutputPlan.create(directory, directory, output, temp, Path.of("result-" + round));
            InputPlan reversed = prepare(reverse, List.of(products, orders)).register(registry);
            assertEquals(first.repositoryKeys().reversed(), reversed.repositoryKeys());
            InputManifest actual = reversed.freeze((entries, included) -> {}).manifest();
            assertEquals(first.task(), reversed.task());
            assertEquals(expected.scopeId(), actual.scopeId());
            assertEquals(expected.inputId(), actual.inputId());
            assertEquals(expected.files(), actual.files());
            assertArrayEquals(original, actual.bytes());
        }
        InputPlan single = prepare(List.of(orders)).register(registry);
        assertNotEquals(first.task().workspaceId(), single.task().workspaceId());
        assertEquals(2, single.freeze((entries, included) -> {}).manifest().files().size());
        assertFalse(Files.exists(directory.resolve("result")));
    }

    @Test
    void onlyExplicitRebindingCanMoveTheExistingWorkspace() throws Exception {
        InputPlan first = prepare(List.of()).register(registry);
        InputManifest original = projected(first);
        Path file = orders.resolve("src/main/java/sample/order/OrderLookup.java");
        Files.writeString(file, Files.readString(file).replace("  public void load", "\r\n  public void load"));
        InputManifest revised = projected(prepare(List.of()).register(registry));
        assertEquals(original.files(), revised.files());
        assertEquals(original.scopeId(), revised.scopeId());
        assertNotEquals(original.inputId(), revised.inputId());
        orders = Files.move(orders, orders.resolveSibling("Moved Orders"));
        Files.writeString(yaml, Files.readString(yaml).replace("../Order Service", "../Moved Orders"));
        WorkspaceDiscovery moved = prepare(List.of());
        assertThrows(WorkspaceException.class, () -> moved.register(registry));
        InputPlan rebound = moved.rebind(registry, first.task().workspaceId(), List.of("orders", "products"));
        assertEquals(first.task(), rebound.task());
        assertThrows(WorkspaceException.class, first::checkBinding);
        assertArrayEquals(revised.bytes(), projected(rebound).bytes());
    }

    @Test
    void yamlSpellingDoesNotAffectIdentityButExplicitScopeSelectionDoes() throws Exception {
        InputPlan first = prepare(List.of()).register(registry);
        InputManifest expected = projected(first);
        String alternate = "# external\n" + Files.readString(yaml).replace(
                "name: demo\ndataset: main", "dataset: 'main'\nname: \"demo\"");
        yaml = Files.writeString(yaml.resolveSibling("workspace.yml"), alternate);
        assertEquals(expected.inputId(), projected(prepare(List.of()).register(registry)).inputId());
        InputPlan reduced = prepare(List.of(), "orders").register(registry);
        assertEquals(first.task().workspaceId(), reduced.task().workspaceId());
        assertNotEquals(first.scopeId(), reduced.scopeId());
        assertNotEquals(first.task().scopeKey(), reduced.task().scopeKey());
        assertEquals(2, projected(reduced).files().size());
    }

    @Test
    void missingProjectionDoesNotRevealConfigurationBytesOrAllowDictionaryChecks() throws Exception {
        InputPlan plan = prepare(List.of()).register(registry);
        InputManifest first = plan.freeze((entries, included) -> {}).manifest();
        String json = new String(first.bytes(), UTF_8);
        assertTrue(json.contains("\"PROPERTIES\",\"UNAVAILABLE\",null,null"));
        assertFalse(json.contains("adae6d1d0b49b251fb4199d77d178a31de939c479eb2ae2e283989b1ae7bb363"));
        Path config = products.resolve("src/main/resources/application.properties");
        Files.writeString(config, Files.readString(config) + "password=synthetic_secret\r\n");
        InputManifest second = prepare(List.of()).register(registry).freeze((entries, included) -> {}).manifest();
        assertArrayEquals(first.bytes(), second.bytes());
        assertFalse(json.contains(input.toString()));
        assertFalse(json.contains("Order Service"));
    }

    @Test
    void scanAndOutdatedPreflightCannotCreateBindings() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(orders), null, List.of());
        WorkspaceDiscovery scan = WorkspaceDiscovery.prepare(request,
                new DiscoveryPolicy(Set.of(orders), Set.of()), TaskBudget.defaults(), null, FileAccessProvider.current());
        assertThrows(WorkspaceException.class, () -> scan.register(registry));
        WorkspaceDiscovery checked = prepare(List.of());
        Files.writeString(yaml, Files.readString(yaml).replace("name: demo", "name: other"));
        assertThrows(WorkspaceException.class, () -> checked.register(registry));
    }

    @Test
    void partialInputUsesStableRepositoryOrderBeforeChargingSharedLimits() throws Exception {
        TaskBudget budget = TaskBudget.defaults().with(FILES, 1);
        List<Path> paths = List.of(orders, products);
        DiscoveryPolicy policy = new DiscoveryPolicy(Set.copyOf(paths), Set.of());
        InputPlan.Result first = null;
        for (List<Path> roots : List.of(paths, paths.reversed())) {
            WorkspaceRequest request = WorkspaceRequest.create(directory, roots, null, List.of());
            InputPlan.Result actual = WorkspaceDiscovery.prepare(request, policy, budget, outputPlan,
                    FileAccessProvider.current()).register(registry).freeze((entries, included) -> {});
            assertFalse(actual.inventory().complete());
            assertEquals(1, actual.manifest().files().size());
            if (first == null) {
                first = actual;
            } else {
                assertEquals(first.manifest().inputId(), actual.manifest().inputId());
                assertEquals(first.inventory(), actual.inventory());
            }
        }
    }

    @Test
    void withdrawalDuringDescriptorParentCheckPreventsASecondOpen() throws Exception {
        WorkspaceRequest request = WorkspaceRequest.create(directory, List.of(), yaml, List.of());
        DiscoveryPolicy grants = new DiscoveryPolicy(Set.of(orders, products), Set.of(), yaml);
        class Revoke extends ForwardingFileAccess {

            boolean armed;
            boolean revoked;
            int reads;

            Revoke() throws WorkspaceException {}

            @Override
            public List<Identity> inspect(DirectoryRequest root) throws WorkspaceException {
                List<Identity> identities = super.inspect(root);
                if (armed && root.path.equals(yaml.getParent())) {
                    revoked = true;
                }
                return identities;
            }

            @Override
            public ByteBuffer read(ReadRequest read) throws WorkspaceException {
                reads++;
                return super.read(read);
            }
        }
        Revoke files = new Revoke();
        InputPlan plan = WorkspaceDiscovery.prepare(request, grants, TaskBudget.defaults(), outputPlan, files)
                .register(registry);
        int initial = files.reads;
        files.armed = true;
        assertThrows(CancellationException.class, () -> plan.freeze((entries, included) -> {
            if (files.revoked) {
                throw new CancellationException();
            }
        }));
        assertTrue(files.revoked);
        assertEquals(initial, files.reads);
    }
}
