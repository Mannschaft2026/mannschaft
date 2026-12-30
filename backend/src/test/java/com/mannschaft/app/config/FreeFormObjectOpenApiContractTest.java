package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: springdoc 2.8.17 更新前に {@code type: object}（自由形式の JSON オブジェクト）だった schema が、
 * 正規生成物 {@code docs/openapi.json} で文字列などの別の型に化けていないことを守る。
 *
 * <p>swagger-core 2.2.47 の OAS 3.1 生成は、{@code Object} 型プロパティへの {@code @Schema(type = "object", nullable = true)}
 * を {@code {"type": ["string", "null"]}} と出した（CMP-261225-2113 で 2 か所）。実際の値は JSON オブジェクトなので、
 * FE の生成型が {@code string | null} になると契約が嘘になる。</p>
 *
 * <p>入力は更新前の生成物から抜き出した JSON Pointer の一覧
 * {@code src/test/resources/openapi_contract/free-form-object-baseline.txt}。各 schema（anyOf / oneOf で
 * null 分岐に包まれた場合はその分岐も）の型は {@code object} と {@code null} だけを許す。
 * 型を持たない {@code {}}（任意の値）は、{@code Object} を OAS 3.1 で表す swagger-core 2.2.47 の既定として許す。</p>
 */
class FreeFormObjectOpenApiContractTest {
    private static final String BASELINE = "/openapi_contract/free-form-object-baseline.txt";
    private static final Set<String> ALLOWED_TYPES = Set.of("object", "null");

    private static JsonNode document;

    @BeforeAll
    static void 正規生成物を読む() throws Exception {
        document = new ObjectMapper().readTree(Files.readString(Path.of("../docs/openapi.json")));
    }

    @Test
    void 更新前にobjectだったschemaが別の型に化けていない() throws IOException {
        List<String> pointers = baseline();
        assertThat(pointers).as("基準の一覧").hasSizeGreaterThan(100);

        List<String> missing = new ArrayList<>();
        List<String> broken = new ArrayList<>();
        for (String pointer : pointers) {
            JsonNode schema = document.at(pointer);
            if (schema.isMissingNode()) {
                missing.add(pointer);
                continue;
            }
            Set<String> types = typesOf(schema);
            if (!ALLOWED_TYPES.containsAll(types) || types.equals(Set.of("null"))) {
                broken.add(pointer + " -> " + types);
            }
        }
        assertThat(broken).as("object 以外の型に化けた schema").isEmpty();
        assertThat(missing).as("基準の一覧に残る、契約から消えた schema（消えたのが正しければ一覧から外す）").isEmpty();
    }

    @Test
    void 代表のnull可オブジェクトはobjectとnullの型を持つ() {
        JsonNode schemas = document.path("components").path("schemas");
        assertThat(typesOf(schemas.path("BetaPerkGrantDetail").path("properties").path("criteriaSnapshot")))
                .containsExactlyInAnyOrder("object", "null");
        assertThat(typesOf(schemas.path("ActivityFeedResponse").path("properties").path("detail")))
                .containsExactlyInAnyOrder("object", "null");
    }

    @Test
    void 判定はstringに化けた型を拾う() {
        ObjectMapper mapper = new ObjectMapper();
        assertThat(typesOf(mapper.createObjectNode().set("type", mapper.createArrayNode().add("string").add("null"))))
                .containsExactlyInAnyOrder("string", "null");
        assertThat(typesOf(mapper.createObjectNode().put("type", "object"))).containsExactly("object");
    }

    /**
     * schema 自身の型と、anyOf / oneOf の各分岐の型を集める。分岐が文書内の参照（{@code #/...}）なら参照先の型を見る。
     * 自由形式だった {@code Object} が構造化 DTO（例: {@code ActivityFeedResponse.detail} → {@code ScheduleFeedDetail}）に
     * 置き換わっても、参照先が object なら型は object のままなので化けたとは扱わない。
     */
    private static Set<String> typesOf(JsonNode schema) {
        return typesOf(schema, new LinkedHashSet<>());
    }

    private static Set<String> typesOf(JsonNode schema, Set<String> visitedRefs) {
        Set<String> types = new LinkedHashSet<>();
        JsonNode type = schema.path("type");
        if (type.isTextual()) types.add(type.asText());
        if (type.isArray()) type.forEach(t -> types.add(t.asText()));
        for (String union : List.of("anyOf", "oneOf")) {
            for (JsonNode branch : schema.path(union)) {
                if (!branch.has("$ref")) {
                    types.addAll(typesOf(branch, visitedRefs));
                    continue;
                }
                String ref = branch.path("$ref").asText();
                if (document != null && ref.startsWith("#/") && visitedRefs.add(ref)) {
                    JsonNode target = document.at(ref.substring(1));
                    if (!target.isMissingNode()) types.addAll(typesOf(target, visitedRefs));
                }
            }
        }
        return types;
    }

    private static List<String> baseline() throws IOException {
        try (InputStream in = FreeFormObjectOpenApiContractTest.class.getResourceAsStream(BASELINE)) {
            assertThat(in).as(BASELINE).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.isBlank() && !line.startsWith("#"))
                    .toList();
        }
    }
}
