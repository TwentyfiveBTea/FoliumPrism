package io.foliumprism.execution.protocol;

import io.foliumprism.execution.protocol.WorkerProtocol.Slot;
import io.foliumprism.model.evidence.EvidenceSource;
import io.foliumprism.model.evidence.EvidenceSource.Location;
import io.foliumprism.model.symbol.Occurrence;
import io.foliumprism.model.symbol.enums.Binding;
import io.foliumprism.model.symbol.enums.SymbolKind;
import io.foliumprism.workspace.input.JavaFacts;
import io.foliumprism.workspace.input.JavaFacts.Call;
import io.foliumprism.workspace.input.JavaFacts.Declaration;
import io.foliumprism.workspace.input.JavaFacts.Step;
import io.foliumprism.workspace.input.JavaFacts.Target;
import io.foliumprism.workspace.input.SourceText.Range;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 对照本次槽位原文核验语言记录。只保留逻辑标识和坐标，跨文件引用待本模块封口后统一检查
 */
final class JavaReceipt {

    private static final Set<String> REASONS = Set.of("", "MISSING_DEPENDENCY", "UNRESOLVED_REFERENCE",
            "UNKNOWN_ARGUMENT", "AMBIGUOUS", "BINDING_CONFLICT", "METHOD_REFERENCE", "LAMBDA_BODY",
            "EXTERNAL_DECLARATION");

    private final String module;
    private final String file;
    private final JavaPositions positions;
    private final EvidenceSource evidence;
    private final List<Declaration> declarations = new ArrayList<>();
    private final List<Integer> bodies = new ArrayList<>();
    private final List<Call> calls = new ArrayList<>();
    private final List<Integer> names = new ArrayList<>();
    private final List<JavaFacts.Annotation> annotations = new ArrayList<>();
    private final Map<Integer, Integer> typeIndices = new HashMap<>();
    private final Set<Integer> clients = new HashSet<>();
    private int indexed;
    private MvcReceipt mvc;
    private int previousName = -1;

    JavaReceipt(String module, Slot slot) throws IOException {
        this.module = module;
        file = slot.fileId();
        evidence = EvidenceSource.javaSource(file, slot.content());
        positions = new JavaPositions(UTF_8.decode(slot.content()).toString());
    }

    /**
     * 调用方核对帧公共字段；本层按封闭字段数校验载荷，拒绝多余内容
     */
    void accept(Map<?, ?> frame, int slot) throws IOException {
        accept(frame, slot, null);
    }

    void accept(Map<?, ?> frame, int slot, String capability) throws IOException {
        require(file.equals(frame.get("file")) && Integer.valueOf(slot).equals(frame.get("slot")));
        int start = number(frame.get("start"));
        int end = number(frame.get("end"));
        try {
            if ("MVC_ANNOTATION".equals(frame.get("code"))) {
                if (mvc == null) {
                    mvc = new MvcReceipt(positions, evidence);
                }
                JavaFacts.Annotation item = mvc.read(frame, start, end, declarations, names);
                if (capability != null) {
                    verifyProducer(item, capability);
                }
                annotations.add(item);
                return;
            }
            require(mvc == null);
            String name = text(frame.get("name"));
            if ("JAVA_DECLARATION".equals(frame.get("code"))) {
                require(frame.size() == 11 && calls.isEmpty() && start > previousName);
                declaration(frame, name, start, end);
                previousName = start;
            } else {
                require(frame.size() == 13 && "JAVA_CALL".equals(frame.get("code")));
                call(frame, name, start, end);
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException();
        }
    }

    /**
     * 共享映射注解须按源码中的声明归属区分生产方。按声明顺序推进，避免同名类型或嵌套类型
     * 借用其他声明的客户端标记，也避免每个方法都重新遍历文件
     */
    private void verifyProducer(JavaFacts.Annotation item, String capability) throws IOException {
        int index = item.declaration();
        while (indexed <= index) {
            Declaration type = declarations.get(indexed);
            if (type.kind() == SymbolKind.TYPE) {
                int body = positions.typeBody(names.get(indexed) + type.name().length());
                require(typeIndices.putIfAbsent(body, indexed) == null);
            }
            indexed++;
        }
        Declaration declaration = declarations.get(index);
        if (declaration.kind() == SymbolKind.TYPE) {
            if (item.name().equals("FeignClient")) {
                require(capability.equals("OPEN_FEIGN") && clients.add(index));
            } else {
                require(capability.equals("SPRING_MVC") && !positions.isInterface(names.get(index)));
            }
            return;
        }
        Integer owner = typeIndices.get(positions.enclosure(names.get(index)));
        require(owner != null);
        Declaration type = declarations.get(owner);
        String path = type.owner().equals("<default>") ? type.name() : type.owner() + "." + type.name();
        require(path.equals(declaration.owner()));
        if (capability.equals("OPEN_FEIGN")) {
            require(clients.contains(owner) && bodies.get(index) < 0);
        } else {
            require(capability.equals("SPRING_MVC") && !positions.isInterface(names.get(owner)));
        }
    }

    private void declaration(Map<?, ?> frame, String name, int start, int end) throws IOException {
        SymbolKind kind = SymbolKind.valueOf(text(frame.get("kind")));
        Binding binding = Binding.valueOf(text(frame.get("binding")));
        String owner = text(frame.get("owner"));
        List<String> signature = strings(frame.get("signature"));
        List<?> span = pair(frame.get("evidence"));
        Location location = evidence.location(number(span.getFirst()), number(span.getLast()));
        Range range = location.range();
        positions.name(name, start, end);
        require(range.startUtf16() <= start && range.endUtf16() >= end);
        if (kind != SymbolKind.METHOD) {
            require(range.startUtf16() == start && range.endUtf16() == end);
        }
        Declaration declaration = new Declaration(kind, owner, name, signature, binding, location);
        declaration.symbol(module, file, declarations.size());
        declarations.add(declaration);
        names.add(start);
        bodies.add(kind == SymbolKind.METHOD || kind == SymbolKind.CONSTRUCTOR
                ? positions.body(end, range.endUtf16(), kind == SymbolKind.CONSTRUCTOR) : -1);
    }

    /**
     * 语句内按先序接收调用，外层和接收者可能从同一位置开始，此时区间必须逐次缩短
     * 声明可在其他文件中，先核验结构和选项数量，再按模块核对引用
     */
    private void call(Map<?, ?> frame, String name, int start, int end) throws IOException {
        int caller = number(frame.get("caller"));
        int ordinal = number(frame.get("ordinal"));
        String reason = text(frame.get("reason"));
        require(REASONS.contains(reason) && caller < bodies.size());
        Location location = evidence.location(start, end);
        positions.call(bodies.get(caller), start, end, name, reason.equals("METHOD_REFERENCE"));
        List<?> path = list(frame.get("anchor"));
        require(path.size() == 1);
        List<?> step = pair(path.getFirst());
        require("statement".equals(step.getFirst()));
        int statement = number(step.getLast());
        int expected = 0;
        if (!calls.isEmpty()) {
            Call last = calls.getLast();
            Range prior = last.location().range();
            require(start > prior.startUtf16() || start == prior.startUtf16() && end < prior.endUtf16());
            if (last.caller() == caller) {
                int previous = last.anchor().getFirst().index();
                require(statement >= previous);
                if (statement == previous) {
                    expected = last.ordinal() + 1;
                }
            }
        }
        require(ordinal == expected);
        String receiver = text(frame.get("receiver"));
        List<String> arguments = strings(frame.get("arguments"));
        new Occurrence.Reference(receiver, name, arguments, reason.isEmpty() ? null : reason);
        List<Target> targets = new ArrayList<>();
        for (Object raw : list(frame.get("targets"))) {
            List<?> pair = pair(raw);
            targets.add(new Target(text(pair.getFirst()), number(pair.getLast())));
        }
        require(new HashSet<>(targets).size() == targets.size() && (!reason.isEmpty() || targets.size() == 1));
        require(!reason.equals("AMBIGUOUS") || targets.size() >= 2);
        require(!reason.equals("EXTERNAL_DECLARATION") || targets.isEmpty());
        calls.add(new Call(caller, List.of(new Step("statement", statement)), ordinal, receiver, name, arguments,
                reason, targets, location));
    }

    JavaFacts finish(Object diagnostics) throws IOException {
        try {
            List<String> codes = strings(diagnostics);
            require(!codes.contains("SYNTAX_ERROR"));
            return new JavaFacts(declarations, calls, codes, false, annotations);
        } catch (IllegalArgumentException invalid) {
            throw new IOException();
        }
    }

    /**
     * 只允许指向本次同一模块内已成功交付的方法。文件可在调用点之后到达
     */
    static void link(Map<String, JavaFacts> files, Runnable check) throws IOException {
        Set<List<?>> keys = new HashSet<>();
        for (JavaFacts facts : files.values()) {
            for (Declaration declaration : facts.declarations()) {
                check.run();
                if (!declaration.provisional()) {
                    require(keys.add(List.of(declaration.kind(), declaration.owner(), declaration.name(),
                            declaration.signature())));
                }
            }
            for (Call call : facts.calls()) {
                check.run();
                for (Target target : call.targets()) {
                    JavaFacts source = files.get(target.file());
                    require(source != null && target.declaration() < source.declarations().size());
                    Declaration method = source.declarations().get(target.declaration());
                    require((method.kind() == SymbolKind.METHOD || method.kind() == SymbolKind.CONSTRUCTOR)
                            && method.name().equals(call.name()));
                    if (call.reason().isEmpty()) {
                        require(method.binding() == Binding.VERIFIED);
                    }
                }
            }
        }
    }

    static int number(Object value) throws IOException {
        require(value instanceof Integer n && n >= 0);
        return (Integer) value;
    }

    static String text(Object value) throws IOException {
        require(value instanceof String);
        return (String) value;
    }

    static List<?> list(Object value) throws IOException {
        require(value instanceof List<?>);
        return (List<?>) value;
    }

    static List<?> pair(Object value) throws IOException {
        List<?> pair = list(value);
        require(pair.size() == 2);
        return pair;
    }

    private static List<String> strings(Object value) throws IOException {
        List<String> strings = new ArrayList<>();
        for (Object item : list(value)) {
            strings.add(text(item));
        }
        return strings;
    }

    static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException();
        }
    }
}
