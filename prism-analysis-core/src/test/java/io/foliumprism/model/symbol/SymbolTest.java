package io.foliumprism.model.symbol;

import io.foliumprism.model.symbol.enums.Binding;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.foliumprism.model.symbol.enums.Binding.*;
import static io.foliumprism.model.symbol.enums.SymbolKind.*;
import static org.junit.jupiter.api.Assertions.*;

class SymbolTest {

    private static final UUID WORKSPACE = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final String MODULE = "module_" + "1".repeat(64);
    private static final String FILE = "file_" + "2".repeat(64);
    private static final String OTHER = "file_" + "3".repeat(64);
    private static final String OWNER = "sample.Order";

    @Test
    void orderedErasedSignatureAndModuleDistinguishOverloads() {
        List<String> parameters = new ArrayList<>(List.of("long", "java.lang.String[]"));
        Symbol method = new Symbol(MODULE, FILE, METHOD, OWNER, "read", parameters, VERIFIED);
        List<String> signature = List.copyOf(parameters);
        parameters.clear();
        assertEquals(List.of(MODULE, "JAVA", "METHOD", OWNER, "read", signature), method.key());
        assertEquals(signature, method.data().get("signature"));
        assertEquals(method.id(WORKSPACE),
                new Symbol(MODULE, OTHER, METHOD, OWNER, "read", signature, SYNTAX_ONLY).id(WORKSPACE));
        assertNotEquals(method.id(WORKSPACE),
                new Symbol(MODULE, FILE, METHOD, OWNER, "read", signature.reversed(), VERIFIED).id(WORKSPACE));
        assertNotEquals(method.id(WORKSPACE),
                new Symbol("module_" + "4".repeat(64), FILE, METHOD, OWNER, "read", signature, VERIFIED).id(WORKSPACE));
    }

    @Test
    void unverifiedTypesAndConflictingDeclarationsNeedDistinctStructuralOrigins() {
        for (Binding binding : List.of(INCOMPLETE, CONFLICT)) {
            List<String> parameters = List.of("?");
            assertThrows(IllegalArgumentException.class,
                    () -> new Symbol(MODULE, FILE, METHOD, OWNER, "read", parameters, binding));
            Symbol first = new Symbol(MODULE, FILE, METHOD, OWNER, "read", parameters, binding, List.of(0, 1));
            Symbol second = new Symbol(MODULE, FILE, METHOD, OWNER, "read", parameters, binding, List.of(0, 2));
            Symbol other = new Symbol(MODULE, OTHER, METHOD, OWNER, "read", parameters, binding, List.of(0, 1));
            assertNotEquals(first.id(WORKSPACE), second.id(WORKSPACE));
            assertNotEquals(first.id(WORKSPACE), other.id(WORKSPACE));
            assertEquals(List.of(0, 1), first.data().get("declaration_path"));
        }
    }

    @Test
    void forbidsInvalidOrFabricatedSignatures() {
        for (String invalid : List.of("?", "java.util.List<Order>", "long arg", "void", "a.b.", "a..b", "")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Symbol(MODULE, FILE, METHOD, OWNER, "read", List.of(invalid), VERIFIED));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new Symbol(MODULE, FILE, FIELD, OWNER, "field", List.of("long"), VERIFIED));
        assertThrows(IllegalArgumentException.class,
                () -> new Symbol(MODULE, FILE, METHOD, OWNER, "read", List.of(), INCOMPLETE, List.of(-1)));
        assertThrows(IllegalArgumentException.class,
                () -> new Symbol(MODULE, FILE, METHOD, OWNER, "read", List.of(), VERIFIED, List.of(0)));
    }

    @Test
    void ownerIsADeclarationScopeAndCannotContainAnArbitrarySourceFragment() {
        assertThrows(IllegalArgumentException.class,
                () -> new Symbol(MODULE, FILE, METHOD, "class X {", "read", List.of(), VERIFIED));
        assertThrows(IllegalArgumentException.class,
                () -> new Symbol(MODULE, FILE, METHOD, "/private/repo/Foo.java", "read", List.of(), VERIFIED));
        Symbol parameter = new Symbol(MODULE, FILE, PARAMETER, "sample.Reader.find(long)", "id", List.of(), VERIFIED);
        assertEquals("sample.Reader.find(long)", parameter.data().get("owner"));
        Symbol constructor = new Symbol(MODULE, FILE, CONSTRUCTOR, OWNER, "<init>", List.of("long"), VERIFIED);
        assertNotEquals(parameter.key(), constructor.key());
    }
}
