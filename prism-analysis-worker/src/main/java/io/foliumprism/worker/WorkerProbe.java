package io.foliumprism.worker;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.core.dom.AST;
import org.eclipse.jdt.core.dom.ASTParser;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.MethodDeclaration;
import org.eclipse.jdt.core.dom.TypeDeclaration;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 仅用内置样例验证工作进程的 JDT 和 JSON 依赖，不接受外部源码或路径。
 */
public final class WorkerProbe {

    private static final int MAX_REQUEST_BYTES = 1024;
    private static final int MAX_REQUEST_NESTING_DEPTH = 1;
    private static final int MAX_REQUEST_NUMBER_LENGTH = 10;
    private static final String SOURCE =
            "public class UserService { public String getUserName() { return \"demo\"; } }";
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(MAX_REQUEST_NESTING_DEPTH)
                            .maxNumberLength(MAX_REQUEST_NUMBER_LENGTH)
                            .build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private WorkerProbe() {
    }

    /**
     * 无参数启动，从标准输入接收一行自检请求，读至 EOF 后输出一行 JSON。
     * 请求无效或自检失败时以非零状态退出，不回显输入内容。
     */
    public static void main(String[] args) {
        try {
            if (args.length != 0) {
                throw new IllegalArgumentException("自检不接受参数");
            }
            System.out.writeBytes(probe(System.in).getBytes(UTF_8));
            if (System.out.checkError()) {
                throw new IOException("自检响应写入失败");
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("Worker probe failed");
            System.exit(1);
        }
    }

    static String probe(InputStream input) throws IOException {
        validateRequest(input);

        ASTParser parser = newParser();
        parser.setSource(SOURCE.toCharArray());
        CompilationUnit unit = (CompilationUnit) parser.createAST(null);
        if (Arrays.stream(unit.getProblems()).anyMatch(IProblem::isError)) {
            throw new IllegalStateException("自检样例解析失败");
        }
        TypeDeclaration type = (TypeDeclaration) unit.types().getFirst();
        MethodDeclaration method = type.getMethods()[0];
        ObjectNode result = JSON.createObjectNode()
                .put("type", type.getName().getIdentifier())
                .put("method", method.getName().getIdentifier())
                .put("returnType", method.getReturnType2().toString())
                .put("offset", method.getName().getStartPosition());
        return JSON.writeValueAsString(result) + "\n";
    }

    static ASTParser newParser() {
        Map<String, String> options = new HashMap<>();
        JavaCore.setComplianceOptions(JavaCore.VERSION_21, options);
        options.put(JavaCore.COMPILER_PB_ENABLE_PREVIEW_FEATURES, JavaCore.DISABLED);
        ASTParser parser = ASTParser.newParser(AST.getJLSLatest());
        parser.setCompilerOptions(options);
        // 仅解析传入的字符，不配置目标类路径或解析外部绑定。
        parser.setResolveBindings(false);
        return parser;
    }

    private static void validateRequest(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_REQUEST_BYTES + 1);
        if (bytes.length > MAX_REQUEST_BYTES) {
            throw new IOException("自检请求超长");
        }
        String line = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (line.lines().count() != 1 || line.endsWith("\r")) {
            throw new IOException("需要单行请求");
        }
        try {
            if (!JSON.createObjectNode().put("op", "probe").equals(JSON.readTree(line))) {
                throw new IOException("不支持的自检请求");
            }
        } catch (JacksonException e) {
            throw new IOException("自检请求格式错误");
        }
    }
}
