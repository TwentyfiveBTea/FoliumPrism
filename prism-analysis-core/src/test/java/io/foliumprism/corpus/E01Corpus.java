package io.foliumprism.corpus;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/**
 * 将受信的虚构双仓样例还原到测试私有目录。变体只引用固定资源，不读取答案或分析器输出。
 */
public final class E01Corpus {

    static final String CONFIG = "config/workspace.yaml";
    static final String ORDERS = "Order Service/";
    static final String PRODUCTS = "Product Service/";
    static final String LOOKUP = ORDERS + "src/main/java/sample/order/OrderLookup.java";
    static final String CLIENT = ORDERS + "src/main/java/sample/order/ProductClient.java";
    static final String CONTROLLER = PRODUCTS + "src/main/java/sample/product/ProductController.java";
    static final String ABOUT = PRODUCTS + "src/main/java/sample/product/AboutController.java";
    static final String PROPERTIES = PRODUCTS + "src/main/resources/application.properties";
    static final String YAML = PRODUCTS + "src/main/resources/application.yaml";

    private static final String BINDING = "  - repo_key: products\n    service_name: products\n";
    private static final String GET = "@GetMapping(\"/{sku}\")";
    private static final String HEADER = "@GetMapping(value=\"/{sku}\", headers=\"X-Mode=detail\")";
    private static final String CALLS = "client.find(id); client.find(id);";
    private static final String READ = "  " + GET + "\r\n"
            + "  public String read(@PathVariable(\"sku\") long sku) { return \"ok\"; }\r\n";

    private final LinkedHashMap<String, String> files = new LinkedHashMap<>();
    private final List<String> selection;

    private E01Corpus(String id) throws IOException {
        for (String path : List.of(CONFIG, LOOKUP, CLIENT, CONTROLLER, ABOUT, PROPERTIES)) {
            files.put(path, new String(resource("input/" + path), UTF_8));
        }
        selection = switch (id) {
            case "F03" -> List.of("orders");
            case "F06", "F06-other" -> List.of("orders", "products", "catalog");
            default -> List.of("orders", "products");
        };
        switch (id) {
            case "F01", "F03" -> {
                // 缩小范围时仍保留未选择的根。
            }
            case "F15" -> reverseRepositories();
            case "F01-auto" -> replace(CONFIG, BINDING, "");
            case "F02", "F05" -> {
                String second = READ.replace("read(", "detail(");
                replace(CONTROLLER, READ, READ + (id.equals("F02") ? second.replace(GET, HEADER) : second));
            }
            case "F04" -> replace(CLIENT, "name=\"products\"", "name=\"${catalog.name}\"");
            case "F04-default" -> replace(CLIENT, "name=\"products\"", "name=\"${catalog.password:synthetic_secret}\"");
            case "F06", "F06-other" -> addCatalog(id.equals("F06") ? "products" : "catalog");
            case "F07" -> replace(CONTROLLER, READ, "");
            case "F08" -> replace(CLIENT, "@FeignClient(", "@FeignClient(url=\"https://catalog.invalid\", ");
            case "F08-unknown" -> replace(CLIENT, "@FeignClient(", "@FeignClient(url=\"${catalog.url}\", ");
            case "F09" -> replace(CONTROLLER, GET, HEADER);
            case "F09-unknown" -> {
                replace(CLIENT, "import org.springframework.web.bind.annotation.GetMapping;",
                        "import org.springframework.web.bind.annotation.RequestMapping;");
                replace(CLIENT, "@GetMapping(\"/{id}\")", "@RequestMapping(value=\"/{id}\", method=Missing.VERB)");
            }
            case "F10" -> {
                replace(CONTROLLER, "import org.springframework.web.bind.annotation.GetMapping;",
                        "import org.springframework.web.bind.annotation.RequestMethod;");
                replace(CONTROLLER, GET, "@RequestMapping(value=\"/{sku}\", method=RequestMethod.GET)");
            }
            case "F10-any" -> replace(CONTROLLER, GET, "@RequestMapping(\"/{sku}\")");
            case "F10-other" -> replace(CONTROLLER, "@RequestMapping(\"/products\")", "@RequestMapping(\"/other\")");
            case "F11" -> {
                replace(ABOUT, "import org.springframework.web.bind.annotation.GetMapping;\r\n", "");
                files.put(PRODUCTS + "src/main/java/sample/product/GetMapping.java",
                        "package sample.product;\r\n@interface GetMapping { String value(); }\r\n");
            }
            case "F11-missing" -> {
                replace(LOOKUP, CALLS, "client.find(Missing.id());");
                files.put(PRODUCTS + "src/main/java/sample/order/Missing.java",
                        "package sample.order;\r\npublic class Missing {\r\n"
                                + "  public static long id() { return 1L; }\r\n}\r\n");
            }
            case "F12" -> {
                replace(CONFIG, BINDING, "");
                replace(CONFIG, "config_files:\n      - src/main/resources/application.properties", "config_files: []");
                files.remove(PROPERTIES);
            }
            case "F12-conflict" -> replace(CONFIG, BINDING, BINDING + BINDING.replace("name: products", "name: other"));
            case "F13-one" -> replace(LOOKUP, CALLS, "client.find(id);");
            case "F13-none" -> replace(LOOKUP, "    " + CALLS + "\r\n", "");
            case "F14" -> replace(LOOKUP, "  public void load", "\r\n  public void load");
            case "F16", "F16-conflict", "F16-overlay" -> useYaml(id);
            case "S01" -> {
                replace(CONFIG, "src/main/resources/application.properties", "../outside.properties");
                files.put("outside.properties", "spring.application.name=outside\r\n");
            }
            case "S04" -> replace(LOOKUP, CALLS, "client.find(;");
            default -> throw new IllegalArgumentException("未知的验收样例");
        }
    }

    private void reverseRepositories() {
        String config = files.get(CONFIG);
        int orders = config.indexOf("  - repo_key: orders");
        int products = config.indexOf("  - repo_key: products");
        int end = config.indexOf("\nbindings:");
        String reversed = config.substring(products, end) + config.substring(orders, products);
        replace(CONFIG, config.substring(orders, end), reversed);
    }

    private void addCatalog(String service) {
        replace(CONFIG, "\nbindings:", """
                  - repo_key: catalog
                    root: "../Catalog Service"
                    module_key: app
                    source_root: src/main/java
                    config_files: []

                bindings:""");
        replace(CONFIG, BINDING, BINDING + "  - repo_key: catalog\n    service_name: " + service + "\n");
        files.put(CONTROLLER.replace(PRODUCTS, "Catalog Service/"),
                files.get(CONTROLLER).replace("read(", "detail(")
                        .replaceFirst("(?s)  @PostMapping.*", "}\r\n"));
    }

    private void useYaml(String id) {
        replace(CONFIG, BINDING, "");
        replace(CONFIG, "application.properties", "application.yaml");
        files.remove(PROPERTIES);
        String name = "spring:\r\n  application:\r\n    name: products\r\n";
        files.put(YAML, switch (id) {
            case "F16-conflict" -> name + "    name: catalog\r\n";
            case "F16-overlay" -> name + "---\r\nspring:\r\n  config:\r\n    activate:\r\n"
                    + "      on-profile: other\r\n  application:\r\n    name: catalog\r\n";
            default -> name;
        });
    }

    private void replace(String path, String anchor, String replacement) {
        String source = files.get(path);
        if (source.indexOf(anchor) < 0 || source.indexOf(anchor) != source.lastIndexOf(anchor)) {
            throw new IllegalStateException("样例变更位置缺失或重复");
        }
        files.put(path, source.replace(anchor, replacement));
    }

    static byte[] resource(String name) throws IOException {
        try (InputStream input = E01Corpus.class.getResourceAsStream("/corpus/e01-mini-v1/" + name)) {
            if (input == null) {
                throw new IOException("缺少验收资源 " + name);
            }
            return input.readAllBytes();
        }
    }

    /**
     * 在已创建的测试私有空目录下新建独立副本。返回本次选择，未选中的仓库仍保留在磁盘上。
     */
    public static List<String> prepare(Path directory, String id) throws IOException {
        E01Corpus corpus = new E01Corpus(id);
        Path root = Files.createDirectory(directory.resolve("fixture"));
        Map<String, String> ordered = id.equals("F15") ? corpus.files.reversed() : corpus.files;
        for (Map.Entry<String, String> file : ordered.entrySet()) {
            Path target = root.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue(), UTF_8, CREATE_NEW);
        }
        return corpus.selection;
    }
}
