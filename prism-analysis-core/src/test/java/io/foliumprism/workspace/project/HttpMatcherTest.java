package io.foliumprism.workspace.project;

import io.foliumprism.model.entity.Condition;
import io.foliumprism.model.entity.Entity;
import io.foliumprism.model.entity.HttpMethods;
import io.foliumprism.resolution.enums.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.foliumprism.resolution.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class HttpMatcherTest {

    private static final List<Integer> SLOT = List.of(0, 0);
    private static final HttpMethods GET = HttpMethods.of("GET");

    @ParameterizedTest
    @CsvSource({
            "/items/,/{id},/items/{sku},ACCEPT",
            "items,{id},/items/{sku},ACCEPT",
            "/items,42,/items/{sku},ACCEPT",
            "/items,{id},/items/42,POSSIBLE",
            "/items,{id},/other/{sku},EXCLUDE",
            "/Items,{id},/items/{sku},EXCLUDE",
            "/items//blue,{id},/items/blue/{sku},EXCLUDE",
            "/items,{id},/items/{sku}/,POSSIBLE",
            "/items,blue/,/items/blue,POSSIBLE",
            "/items,blue,/items/%62lue,POSSIBLE",
            "/items,a%2Fb,/items/a/b,POSSIBLE",
            "/items,a%2Fb,/items/a%2Fb,ACCEPT",
            "/items,{id},/items/{sku}/extra,EXCLUDE"
    })
    void comparesAllSegmentsWithoutDecodingOrAssumingTrailingSlashPolicy(
            String prefix, String suffix, String route, Verdict expected) {
        Entity request = Entity.request("method", SLOT, "client", "shop", GET, List.of(prefix, suffix), List.of());
        Entity endpoint = endpoint(route, GET, List.of());
        assertEquals(expected, new HttpMatcher(request).compare(endpoint).verdict());
    }

    @ParameterizedTest
    @ValueSource(strings = {"WILDCARD", "REGEX", "DYNAMIC", "RESTRICTED"})
    void unresolvedPathIsNotTheEmptyPathOrAWildcard(String reason) {
        Condition gap = new Condition("PATH", reason, null, false, "source");
        HttpMatcher known = new HttpMatcher(request(GET, List.of()));
        HttpMatcher unknown = new HttpMatcher(request(GET, List.of(gap)));
        assertEquals(POSSIBLE, known.compare(endpoint("", GET, List.of(gap))).verdict());
        assertEquals(POSSIBLE, unknown.compare(endpoint("/other", GET, List.of())).verdict());
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE"})
    void intersectsDeclaredMethodSetsWithoutExpandingUnknownOrImplyingHead(String verb) {
        HttpMethods methods = HttpMethods.of(verb);
        HttpMatcher matcher = new HttpMatcher(request(methods, List.of()));
        assertEquals(ACCEPT, matcher.compare(endpoint("/items", HttpMethods.any(), List.of())).verdict());
        HttpMethods alternatives = verb.equals("GET") ? GET : HttpMethods.of("GET", verb);
        assertEquals(ACCEPT, matcher.compare(endpoint("/items", alternatives, List.of())).verdict());
        assertEquals(POSSIBLE, matcher.compare(endpoint("/items", HttpMethods.unknown(), List.of())).verdict());
        if (!verb.equals("GET")) {
            assertEquals(EXCLUDE, matcher.compare(endpoint("/items", GET, List.of())).verdict());
        }
        Entity endpoint = endpoint("/items", methods, List.of());
        assertEquals(ACCEPT, new HttpMatcher(request(HttpMethods.any(), List.of())).compare(endpoint).verdict());
        assertEquals(POSSIBLE, new HttpMatcher(request(HttpMethods.unknown(), List.of())).compare(endpoint).verdict());
    }

    @ParameterizedTest
    @CsvSource({
            "HEADER.X-Mode,=,brief,HEADER.x-mode,=,brief,ACCEPT",
            "HEADER.X-Mode,=,brief,HEADER.X-Mode,=,detail,EXCLUDE",
            "HEADER.X-Mode,=,brief,HEADER.X-Mode,!=,brief,EXCLUDE",
            "PARAM.id,=,42,PARAM.id,PRESENT,id,ACCEPT",
            "PARAM.id,=,42,PARAM.ID,PRESENT,ID,POSSIBLE",
            "PARAM.id,PRESENT,id,PARAM.id,=,42,POSSIBLE",
            "PARAM.id,ABSENT,id,PARAM.id,=,42,EXCLUDE",
            "PARAM.id,!=,42,PARAM.id,=,42,EXCLUDE",
            "PARAM.id,=,42,PARAM.id,!=,12,ACCEPT",
            "PARAM.id,PRESENT,id,PARAM.id,ABSENT,id,EXCLUDE",
            "PRODUCES,=,text/plain,PRODUCES,=,text/*,ACCEPT",
            "PRODUCES,=,text/plain,PRODUCES,=,application/json,EXCLUDE",
            "CONSUMES,=,text/plain,CONSUMES,!=,text/plain,EXCLUDE",
            "CONSUMES,=,application/json,CONSUMES,=,*/*,ACCEPT",
            "CONSUMES,=,application/json,PRODUCES,=,application/json,POSSIBLE"
    })
    void comparesOnlyKnownValuesInTheRightDimension(String field, String operator, String value, String name,
                                                    String required, String operand, Verdict expected) {
        Condition sent = new Condition(field, operator, value, true, "caller");
        Condition restriction = new Condition(name, required, operand, true, "handler");
        HttpMatcher matcher = new HttpMatcher(request(GET, List.of(sent)));
        assertEquals(expected, matcher.compare(endpoint("/items", GET, List.of(restriction))).verdict());
    }

    @Test
    void mediaAlternativesAreDisjunctiveAndUnknownValuesCannotProveMismatch() {
        Condition json = new Condition("CONSUMES", "=", "application/json", true, "json");
        Condition text = new Condition("CONSUMES", "=", "text/plain", true, "text");
        Condition gap = new Condition("CONSUMES", "DYNAMIC", null, false, "gap");
        HttpMatcher matcher = new HttpMatcher(request(GET, List.of(json)));
        assertEquals(ACCEPT, matcher.compare(endpoint("/items", GET, List.of(text, json))).verdict());
        assertEquals(POSSIBLE, matcher.compare(endpoint("/items", GET, List.of(text, gap))).verdict());
        assertEquals(POSSIBLE, new HttpMatcher(request(GET, List.of(text, gap)))
                .compare(endpoint("/items", GET, List.of(json))).verdict());
    }

    @Test
    void mediaWildcardDoesNotHideASeparateVerifiedAlternative() {
        Condition text = new Condition("PRODUCES", "=", "text/*", true, "wildcard");
        Condition json = new Condition("PRODUCES", "=", "application/json", true, "json");
        Condition excluded = new Condition("PRODUCES", "!=", "text/html", true, "html");
        Entity endpoint = endpoint("/items", GET, List.of(excluded));
        for (List<Condition> alternatives : List.of(List.of(text, json), List.of(json, text))) {
            assertEquals(ACCEPT, new HttpMatcher(request(GET, alternatives)).compare(endpoint).verdict());
        }
    }

    @Test
    void unknownConstraintsCannotMaskOtherKnownContradictions() {
        Condition gap = new Condition("HEADER", "RESTRICTED", null, false, "gap");
        Condition sent = new Condition("PARAM.id", "=", "42", true, "id");
        Condition absent = new Condition("PARAM.id", "ABSENT", "id", true, "other");
        HttpMatcher matcher = new HttpMatcher(request(HttpMethods.unknown(), List.of(gap, sent)));
        assertEquals(EXCLUDE, matcher.compare(endpoint("/items", GET, List.of(gap, absent))).verdict());
        assertEquals(POSSIBLE, matcher.compare(endpoint("/items", GET, List.of())).verdict());
        assertEquals(POSSIBLE, new HttpMatcher(request(GET, List.of(sent, absent)))
                .compare(endpoint("/items", GET, List.of())).verdict());
        assertEquals(EXCLUDE, new HttpMatcher(request(GET, List.of(gap)))
                .compare(endpoint("/items", HttpMethods.of("POST"), List.of())).verdict());
    }

    private static Entity request(HttpMethods methods, List<Condition> conditions) {
        return Entity.request("method", SLOT, "client", "shop", methods, List.of("/items"), conditions);
    }

    private static Entity endpoint(String path, HttpMethods methods, List<Condition> conditions) {
        return Entity.endpoint("handler", SLOT, "controller", "service", methods, List.of(path), conditions);
    }
}
