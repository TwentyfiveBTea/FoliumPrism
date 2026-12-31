package io.foliumprism.model.symbol;

import io.foliumprism.model.Fact;
import io.foliumprism.model.enums.RecordType;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Java 声明。参数按声明顺序提供擦除类型，签名不含返回类型、泛型和修饰符
 * 未解及冲突声明须附文件内的结构路径，单项未知类型标为 {@code ?}
 */
public record Symbol(String moduleId, String fileId, SymbolKind kind, String owner, String name,
                     List<String> signature, Binding binding, List<Integer> declarationPath) implements Fact {

    private static final String IDENTIFIER = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+";
    private static final Pattern TYPE = Pattern.compile(IDENTIFIER + "(?:\\." + IDENTIFIER + ")*+(?:\\[\\])*+");
    private static final Pattern NAME = Pattern.compile(IDENTIFIER);
    private static final Pattern SCOPE = Pattern.compile("[\\p{javaJavaIdentifierPart}.(),\\[\\]?<>]+");

    public Symbol(String moduleId, String fileId, SymbolKind kind, String owner, String name,
                  List<String> signature, Binding binding) {
        this(moduleId, fileId, kind, owner, name, signature, binding, List.of());
    }

    public Symbol {
        Objects.requireNonNull(kind);
        Objects.requireNonNull(binding);
        signature = List.copyOf(signature);
        declarationPath = List.copyOf(declarationPath);
        boolean provisional = binding == Binding.INCOMPLETE || binding == Binding.CONFLICT;
        if (moduleId.isBlank() || fileId.isBlank() || !SCOPE.matcher(owner).matches()
                || owner.chars().anyMatch(Character::isISOControl)
                || !validName(name) && !(kind == SymbolKind.CONSTRUCTOR && "<init>".equals(name))
                || !signature.isEmpty() && kind != SymbolKind.METHOD && kind != SymbolKind.CONSTRUCTOR
                || signature.stream().anyMatch(type -> !validType(type, provisional))) {
            throw new IllegalArgumentException("声明标识或擦除签名无效");
        }
        boolean located = !declarationPath.isEmpty();
        if (provisional != located || declarationPath.stream().anyMatch(index -> index < 0)) {
            throw new IllegalArgumentException("声明结构来源与绑定状态不符");
        }
    }

    static boolean validType(String type, boolean allowUnknown) {
        return allowUnknown && "?".equals(type) || TYPE.matcher(type).matches()
                && !type.equals("void") && !type.startsWith("void[") && type.chars().noneMatch(Character::isISOControl);
    }

    static boolean validName(String name) {
        return NAME.matcher(name).matches() && name.chars().noneMatch(Character::isISOControl);
    }

    @Override
    public RecordType type() {
        return RecordType.SYMBOL;
    }

    @Override
    public List<?> key() {
        return declarationPath.isEmpty() ? List.of(moduleId, "JAVA", kind.name(), owner, name, signature)
                : List.of(moduleId, "JAVA", kind.name(), owner, name, signature, fileId, declarationPath);
    }

    @Override
    public Map<String, ?> data() {
        Map<String, Object> fields = new HashMap<>(Map.of("module_id", moduleId, "file_id", fileId,
                "language", "JAVA", "symbol_kind", kind.name(), "owner", owner, "name", name,
                "signature", signature, "binding", binding.name()));
        if (!declarationPath.isEmpty()) {
            fields.put("declaration_path", declarationPath);
        }
        return Map.copyOf(fields);
    }
}
