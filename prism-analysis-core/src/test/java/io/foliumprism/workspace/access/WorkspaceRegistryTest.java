package io.foliumprism.workspace.access;

import io.foliumprism.workspace.access.SecureFileAccess.DirectoryRequest;
import io.foliumprism.workspace.access.SecureFileAccess.Identity;
import io.foliumprism.workspace.access.WorkspaceAccess.Root;
import io.foliumprism.workspace.access.WorkspaceDiscovery.Source;
import io.foliumprism.workspace.access.WorkspaceRegistry.Binding;
import io.foliumprism.workspace.configuration.Repository;
import io.foliumprism.workspace.configuration.WorkspaceDescription;
import io.foliumprism.workspace.configuration.WorkspaceRequest;
import io.foliumprism.workspace.exception.WorkspaceException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.foliumprism.workspace.enums.WorkspaceRejectionReason.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceRegistryTest {

    private final Path base = Path.of("synthetic").toAbsolutePath();
    private final Path left = base.resolve("left/app");
    private final Path right = base.resolve("right/app");
    private final WorkspaceRegistry registry = new WorkspaceRegistry(UUID.randomUUID(), base.resolve("state"));

    private record Directory(Path path) implements Identity {}

    private WorkspaceDescription direct(Path... roots) throws WorkspaceException {
        return WorkspaceRequest.create(base, List.of(roots), null, List.of()).resolve(null);
    }

    private List<Source> sources(WorkspaceDescription description) {
        return description.repositories().stream().map(repository -> new Source(repository,
                new Root(new DirectoryRequest(repository.root(), false),
                        List.of(new Directory(repository.root().getParent()), new Directory(repository.root()))),
                List.of())).toList();
    }

    private Binding register(WorkspaceDescription description) throws WorkspaceException {
        return registry.register(description, sources(description));
    }

    @Test
    void sameNamedRootsKeepTheirOwnRandomKeysInRequestOrder() throws WorkspaceException {
        WorkspaceDescription pair = direct(left, right);
        Binding first = register(pair);
        WorkspaceDescription registered = first.description();
        assertEquals(4, registered.workspaceId().version());
        Repository leftRepo = registered.repositories().getFirst();
        Repository rightRepo = registered.repositories().getLast();
        assertEquals(left, leftRepo.root());
        assertEquals(right, rightRepo.root());
        assertNotEquals(leftRepo.repoKey(), rightRepo.repoKey());
        for (Repository repository : registered.repositories()) {
            assertTrue(repository.repoKey().matches(
                    "r-[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}"));
        }
        WorkspaceDescription reordered = register(direct(right, left)).description();
        assertEquals(registered.workspaceId(), reordered.workspaceId());
        assertEquals(List.of(rightRepo, leftRepo), reordered.repositories());
        assertNull(pair.repositories().getFirst().repoKey());
        assertNotEquals(registered.workspaceId(), register(direct(left)).description().workspaceId());
        assertEquals(registered, register(pair).description());
        first.check();
    }

    @Test
    void missingOrReplacedRootCannotShrinkOrOverwriteTheOriginalRegistration() throws WorkspaceException {
        WorkspaceDescription pair = direct(left, right);
        List<Source> complete = sources(pair);
        Source missing = new Source(pair.repositories().getLast(), null, List.of());
        List<Source> incomplete = List.of(complete.getFirst(), missing);
        assertEquals(INACCESSIBLE, assertThrows(WorkspaceException.class,
                () -> registry.register(pair, incomplete)).reason());
        Binding initial = register(pair);
        assertEquals(INACCESSIBLE, assertThrows(WorkspaceException.class,
                () -> registry.register(pair, incomplete)).reason());
        Source replaced = new Source(missing.repository(), new Root(new DirectoryRequest(right, false),
                List.of(new Directory(base), new Directory(right))), List.of());
        WorkspaceException failure = assertThrows(WorkspaceException.class,
                () -> registry.register(pair, List.of(complete.getFirst(), replaced)));
        assertEquals(CHANGED, failure.reason());
        assertFalse(failure.toString().contains(right.toString()));
        assertEquals(initial.description(), register(pair).description());
        initial.check();
    }

    private Repository repository(Path root, String key) {
        return new Repository(root, key, "app", Path.of("java"), List.of(), false);
    }

    private WorkspaceDescription yaml(UUID id, Repository... selected) {
        return new WorkspaceDescription(id, "demo", "sample", "local", List.of(selected),
                Map.of(selected[0].repoKey(), "sample"), 2 - selected.length);
    }

    @Test
    void freezesOnlyTheApprovedOutputAliasWithoutChangingIdentityOrRequestName() throws WorkspaceException {
        Repository orders = repository(left, "orders");
        WorkspaceDescription request = yaml(UUID.randomUUID(), orders);
        Binding first = register(request);
        assertEquals("订单服务", first.outputAlias("订单服务"));
        assertTrue(first.commitOutputs("订单服务", Map.of(base.resolve("orders"), new OutputPlan.Owner(
                request.workspaceId(), UUID.randomUUID()))));
        Binding again = register(request);
        assertEquals("订单服务", again.outputAlias("renamed"));
        assertEquals(request, again.description());
        assertEquals("demo", register(yaml(UUID.randomUUID(), orders)).outputAlias(null));
        assertEquals("workspace", register(direct(right)).outputAlias(null));
        WorkspaceDescription unsafe = new WorkspaceDescription(UUID.randomUUID(), "D:temp", "sample", "local",
                List.of(orders), Map.of(), 0);
        Binding fallback = register(unsafe);
        assertThrows(WorkspaceException.class, () -> fallback.outputAlias("../outside"));
        assertEquals("workspace", fallback.outputAlias(null));
        WorkspaceDescription moved = yaml(request.workspaceId(), repository(right, "orders"));
        Binding rebound = registry.rebind(moved, sources(moved), request.workspaceId(), List.of("orders"));
        assertEquals("订单服务", rebound.outputAlias(null));
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> first.outputAlias(null)).reason());
    }

    @Test
    void yamlOnlyBindsSelectedKeysAndVerifiesEachNewlyAuthorizedRoot() throws WorkspaceException {
        UUID id = UUID.randomUUID();
        Repository orders = repository(left, "orders");
        Repository products = repository(right, "products");
        WorkspaceDescription subset = yaml(id, orders);
        assertEquals(subset, register(subset).description());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> register(yaml(id, repository(right, "orders")))).reason());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> register(yaml(id, repository(left, "products")))).reason());
        WorkspaceDescription all = yaml(id, orders, products);
        assertEquals(all, register(all).description());
        assertEquals(subset, register(subset).description());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> register(yaml(id, repository(base.resolve("other"), "third")))).reason());
        WorkspaceDescription byPath = register(direct(left, right)).description();
        assertNotEquals(id, byPath.workspaceId());
        String orderKey = byPath.repositories().getFirst().repoKey();
        WorkspaceDescription linked = yaml(byPath.workspaceId(), repository(left, orderKey));
        assertEquals(linked, register(linked).description());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> register(yaml(byPath.workspaceId(), orders))).reason());
    }

    @Test
    void privateSessionsNeverSharePathOrTaskIdentities() throws WorkspaceException {
        UUID principal = UUID.randomUUID();
        WorkspaceRegistry first = new WorkspaceRegistry(principal, base.resolve("state"));
        WorkspaceRegistry otherState = new WorkspaceRegistry(principal, base.resolve("alternative"));
        WorkspaceDescription request = direct(left);
        List<Source> sources = sources(request);
        UUID workspace = first.register(request, sources).description().workspaceId();
        assertEquals(registry.stateRoot(), first.stateRoot());
        assertNotEquals(first.stateRoot(), otherState.stateRoot());
        assertNotEquals(workspace, registry.register(request, sources).description().workspaceId());
        assertNotEquals(workspace, otherState.register(request, sources).description().workspaceId());
        String scope = "a".repeat(64);
        UUID key = first.scopeKey(scope);
        assertEquals(4, key.version());
        assertEquals(key, first.scopeKey(scope));
        assertNotEquals(key, first.scopeKey("a".repeat(63) + "b"));
        assertNotEquals(key, otherState.scopeKey(scope));
        assertNotEquals(key, registry.scopeKey(scope));
        assertFalse(first.toString().contains(base.toString()));
        assertFalse(first.toString().contains(principal.toString()));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceRegistry(principal, Path.of("state")));
    }

    @Test
    void explicitMoveUsesOriginalKeysAndInvalidatesEvenAfterMovingBack() throws WorkspaceException {
        WorkspaceDescription initial = direct(left, right);
        Binding original = register(initial);
        UUID id = original.description().workspaceId();
        List<String> keys = original.description().repositories().stream().map(Repository::repoKey).toList();
        WorkspaceDescription moved = direct(right, base.resolve("new/app"));
        Binding changed = registry.rebind(moved, sources(moved), id, keys.reversed());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, original::check).reason());
        assertEquals(id, changed.description().workspaceId());
        assertEquals(keys.reversed(), changed.description().repositories().stream().map(Repository::repoKey).toList());
        assertEquals(changed.description(), register(moved).description());
        changed.check();
        Binding returned = registry.rebind(initial, sources(initial), id, keys);
        assertEquals(original.description(), returned.description());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, changed::check).reason());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, original::check).reason());
        assertNotEquals(id, register(moved).description().workspaceId());
        returned.check();
    }

    @Test
    void rebindCannotStealARegistrationOrLeaveAPartialChange() throws WorkspaceException {
        WorkspaceDescription pair = direct(left, right);
        WorkspaceDescription occupied = direct(left, base.resolve("other"));
        Binding original = register(pair);
        Binding other = register(occupied);
        UUID id = original.description().workspaceId();
        List<String> keys = original.description().repositories().stream().map(Repository::repoKey).toList();
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> registry.rebind(occupied, sources(occupied), id, keys)).reason());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> registry.rebind(pair, sources(pair), UUID.randomUUID(), keys)).reason());
        for (List<String> invalid : List.of(List.of(keys.getFirst()), List.of(keys.getFirst(), "unknown"),
                List.of(keys.getFirst(), keys.getFirst()))) {
            assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                    () -> registry.rebind(pair, sources(pair), id, invalid)).reason());
        }
        List<Source> originals = sources(pair);
        Source first = originals.getFirst();
        Source alias = new Source(originals.getLast().repository(),
                new Root(new DirectoryRequest(right, false), first.root().chain()), List.of());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> registry.rebind(pair, List.of(first, alias), id, keys)).reason());
        assertEquals(original.description(), register(pair).description());
        assertEquals(other.description(), register(occupied).description());
        original.check();
        other.check();
    }

    @Test
    void concurrentFirstSelectionInDifferentOrdersIssuesOnlyOneRegistration() throws Exception {
        CyclicBarrier ready = new CyclicBarrier(2);
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Binding> forward = callers.submit(() -> compete(ready, direct(left, right)));
            Future<Binding> reverse = callers.submit(() -> compete(ready, direct(right, left)));
            Binding first = forward.get(5, TimeUnit.SECONDS);
            Binding second = reverse.get(5, TimeUnit.SECONDS);
            assertEquals(first.description().workspaceId(), second.description().workspaceId());
            assertEquals(first.description().repositories(), second.description().repositories().reversed());
            first.check();
            second.check();
        }
    }

    private Binding compete(CyclicBarrier ready, WorkspaceDescription request) throws Exception {
        List<Source> verified = sources(request);
        ready.await(5, TimeUnit.SECONDS);
        return registry.register(request, verified);
    }

    @Test
    void anotherPathForTheSamePhysicalSelectionRequiresExplicitRebinding() throws WorkspaceException {
        WorkspaceDescription original = direct(left);
        Binding current = register(original);
        UUID id = current.description().workspaceId();
        String key = current.description().repositories().getFirst().repoKey();
        WorkspaceDescription moved = direct(right);
        Source movedRoot = new Source(moved.repositories().getFirst(), new Root(new DirectoryRequest(right, false),
                List.of(new Directory(right.getParent()), new Directory(left))), List.of());
        List<Source> verified = List.of(movedRoot);
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> registry.register(moved, verified)).reason());
        current.check();
        Binding rebound = registry.rebind(moved, verified, id, List.of(key));
        assertEquals(rebound.description(), registry.register(moved, verified).description());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, () -> register(original)).reason());
        assertEquals(id, rebound.description().workspaceId());
    }

    @Test
    void descriptorRebindRequiresMatchingIdAndKeysAndLeavesPathSelectionAlone() throws WorkspaceException {
        UUID id = UUID.randomUUID();
        Repository products = repository(right, "products");
        WorkspaceDescription original = yaml(id, repository(left, "orders"), products);
        Binding descriptor = register(original);
        Binding byPath = register(direct(left, right));
        WorkspaceDescription moved = yaml(id, repository(base.resolve("new/app"), "orders"), products);
        List<String> keys = List.of("orders", "products");
        assertEquals(CHANGED, assertThrows(WorkspaceException.class,
                () -> registry.rebind(moved, sources(moved), byPath.description().workspaceId(), keys)).reason());
        assertEquals(INVALID_INPUT, assertThrows(WorkspaceException.class,
                () -> registry.rebind(moved, sources(moved), id, keys.reversed())).reason());
        descriptor.check();
        assertEquals(moved, registry.rebind(moved, sources(moved), id, keys).description());
        assertEquals(CHANGED, assertThrows(WorkspaceException.class, descriptor::check).reason());
        assertEquals(moved, register(moved).description());
        assertEquals(byPath.description(), register(direct(left, right)).description());
        byPath.check();
    }
}
