package io.foliumprism.exchange;

import com.networknt.schema.ExecutionContext;
import com.networknt.schema.InvalidSchemaException;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.ValidationLimitExceededException;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.serialization.JsonMapperFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.networknt.schema.ValidationLimitExceededException.LimitKind.EVALUATION_DEPTH;
import static com.networknt.schema.ValidationLimitExceededException.LimitKind.EVALUATION_STEPS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证仅含 JSON 的校验器能在受限资源和执行预算下处理 2020-12 模式。
 */
class SchemaCompatibilityTest {

    private static final int MAX_EVALUATION_STEPS = 100;
    private static final int MAX_EVALUATION_DEPTH = 8;
    private static final Map<String, String> SCHEMAS = Map.of(
            "https://schemas.invalid/value", "{\"const\":0.12345678901234567891}");
    private static final String TUPLE = """
            {"$schema":"https://json-schema.org/draft/2020-12/schema",
             "type":"array","prefixItems":[{"$ref":"https://schemas.invalid/value"}],"items":false}
            """;

    private final List<String> resolutions = new ArrayList<>();
    private final List<String> fallbacks = new ArrayList<>();
    private final SchemaRegistry registry = SchemaRegistry.withDialect(Dialects.getDraft202012(),
            builder -> builder.schemaLoader(loader -> loader
                    .fetchRemoteResources(false)
                    .allow(iri -> SCHEMAS.containsKey(iri.toString()))
                    // 此观测点位于许可检查之后、内置类路径查找之前。
                    .schemaIdResolvers(ids -> ids.add(iri -> {
                        resolutions.add(iri.toString());
                        return null;
                    }))
                    .resourceLoaders(resources -> resources.resources(SCHEMAS).add(iri -> {
                        fallbacks.add(iri.toString());
                        return null;
                    }))));

    @Test
    void validatesTupleElementsWithoutLosingDecimalPrecision() {
        assertNull(getClass().getResource("/tools/jackson/dataformat/yaml/YAMLMapper.class"));
        Schema schema = registry.getSchema(TUPLE);
        ObjectMapper mapper = JsonMapperFactory.getInstance();
        Consumer<ExecutionContext> limits = limits(MAX_EVALUATION_STEPS, MAX_EVALUATION_DEPTH);
        assertTrue(schema.validate(mapper.readTree("[0.12345678901234567891]"), limits).isEmpty());
        List<com.networknt.schema.Error> errors = schema.validate(
                mapper.readTree("[0.12345678901234567892]"), limits);
        assertEquals(1, errors.size());
        assertEquals("const", errors.getFirst().getKeyword());
        assertEquals("/0", errors.getFirst().getInstanceLocation().toString());
        assertEquals(List.of("https://schemas.invalid/value"), resolutions);
        assertTrue(fallbacks.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://schemas.invalid/value-extra", "file:///outside.json", "classpath:/outside.json"})
    void rejectsUnknownReferencesBeforeResourceLookup(String reference) {
        JsonNode input = JsonMapperFactory.getInstance().readTree("null");
        assertThrows(InvalidSchemaException.class, () ->
                registry.getSchema("{\"$ref\":\"" + reference + "\"}")
                        .validate(input, limits(MAX_EVALUATION_STEPS, MAX_EVALUATION_DEPTH)));
        assertTrue(resolutions.isEmpty());
        assertTrue(fallbacks.isEmpty());
    }

    @Test
    void rejectsUnregisteredDialectBeforeResourceLookup() {
        assertThrows(InvalidSchemaException.class, () ->
                registry.getSchema("{\"$schema\":\"https://schemas.invalid/dialect\"}"));
        assertTrue(resolutions.isEmpty());
        assertTrue(fallbacks.isEmpty());
    }

    @Test
    void distinguishesIncompleteValidationFromSchemaViolations() {
        Schema schema = registry.getSchema(TUPLE);
        JsonNode input = JsonMapperFactory.getInstance().readTree("[0.12345678901234567891]");
        ValidationLimitExceededException steps = assertThrows(ValidationLimitExceededException.class,
                () -> schema.validate(input, limits(1, MAX_EVALUATION_DEPTH)));
        ValidationLimitExceededException depth = assertThrows(ValidationLimitExceededException.class,
                () -> schema.validate(input, limits(MAX_EVALUATION_STEPS, 1)));
        assertEquals(EVALUATION_STEPS, steps.getLimitKind());
        assertEquals(EVALUATION_DEPTH, depth.getLimitKind());
        assertTrue(schema.validate(input, limits(MAX_EVALUATION_STEPS, MAX_EVALUATION_DEPTH)).isEmpty());
    }

    private static Consumer<ExecutionContext> limits(int steps, int depth) {
        return context -> context.executionConfig(config -> config.maxEvaluationSteps(steps).maxEvaluationDepth(depth));
    }
}
