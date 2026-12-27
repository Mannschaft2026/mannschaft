package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: 正規生成物 {@code docs/openapi.json} の全体を走査し、{@code $ref} を持つ schema に
 * {@code type}/{@code types} が並ぶ箇所が無いことを守る。
 *
 * <p>swagger-core 2.2.47（springdoc 2.8.17）の OAS 3.1 変換は {@code @Schema(nullable = true)} の参照を
 * {@code {"$ref": X, "type": "null"}} と出す。これは「X に合い、かつ null」で、どの値も通らない
 * 壊れた契約になる（CMP-261225-2113 で 22 か所を検出）。null を許す参照は
 * {@code anyOf: [{$ref: X}, {type: "null"}]} で表す。</p>
 */
class ReferenceNullTypeOpenApiContractTest {
    private static JsonNode document;

    @BeforeAll
    static void 正規生成物を読む() throws Exception {
        document = new ObjectMapper().readTree(Files.readString(Path.of("../docs/openapi.json")));
    }

    @Test
    void 参照を持つschemaに型が並ばない() {
        List<String> broken = new ArrayList<>();
        walk(document, "#", broken);
        assertThat(broken).as("$ref と type/types が同じ schema に並ぶ箇所").isEmpty();
    }

    @Test
    void null可の参照はanyOfのnull分岐で表す() {
        JsonNode property = document.path("components").path("schemas").path("TeamResponse")
                .path("properties").path("visibilityTransition");
        assertThat(property.has("$ref")).isFalse();
        assertThat(property.path("anyOf").get(0).path("$ref").asText())
                .isEqualTo("#/components/schemas/TeamVisibilityTransitionDto");
        assertThat(property.path("anyOf").get(1).path("type").asText()).isEqualTo("null");
    }

    /**
     * null 分岐を持つ anyOf の他の分岐に "null" 型を重ねない。重なると FE の生成型が {@code (number | null) | null} になる
     * （CMP-261225-2113 でチームポイント・点呼開始候補・告知プレビューの 20 か所を検出）。
     */
    @Test
    void null分岐を持つanyOfの他の分岐はnull型を持たない() {
        List<String> doubled = new ArrayList<>();
        walkDoubledNull(document, "#", doubled);
        assertThat(doubled).as("anyOf の null 分岐と、null 型を含む他の分岐が並ぶ箇所").isEmpty();
    }

    private static void walkDoubledNull(JsonNode node, String pointer, List<String> doubled) {
        if (node.isObject()) {
            JsonNode anyOf = node.path("anyOf");
            if (anyOf.isArray() && hasNullBranch(anyOf)) {
                for (int i = 0; i < anyOf.size(); i++) {
                    JsonNode type = anyOf.get(i).path("type");
                    if (type.isArray() && type.size() > 1 && containsNull(type)) doubled.add(pointer + "/anyOf/" + i);
                }
            }
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                walkDoubledNull(field.getValue(), pointer + "/" + field.getKey(), doubled);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) walkDoubledNull(node.get(i), pointer + "/" + i, doubled);
        }
    }

    private static boolean hasNullBranch(JsonNode anyOf) {
        for (JsonNode branch : anyOf) {
            JsonNode type = branch.path("type");
            if (!branch.has("$ref") && (type.asText().equals("null") || (type.isArray() && type.size() == 1
                    && containsNull(type)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsNull(JsonNode types) {
        for (JsonNode type : types) if (type.asText().equals("null")) return true;
        return false;
    }

    private static void walk(JsonNode node, String pointer, List<String> broken) {
        if (node.isObject()) {
            if (node.has("$ref") && (node.has("type") || node.has("types"))) broken.add(pointer);
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                walk(field.getValue(), pointer + "/" + field.getKey(), broken);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) walk(node.get(i), pointer + "/" + i, broken);
        }
    }
}
