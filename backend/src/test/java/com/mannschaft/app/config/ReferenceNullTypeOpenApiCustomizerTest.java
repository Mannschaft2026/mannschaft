package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.loyalty.dto.OperationCatalog;
import com.mannschaft.app.loyalty.dto.SelfAwardResult;
import com.mannschaft.app.loyalty.openapi.LoyaltyOpenApiNullableCustomizer;
import com.mannschaft.app.ranch.dto.HatchResponse;
import com.mannschaft.app.ranch.dto.RanchState;
import com.mannschaft.app.ranch.openapi.RanchOpenApiNullableCustomizer;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.core.util.Json31;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OpenApiCustomizer;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 実 converter と OAS 3.1 serializer の JSON で、参照の null 型を anyOf の null 分岐へそろえることを検査する。 */
class ReferenceNullTypeOpenApiCustomizerTest {
    private final ReferenceNullTypeOpenApiCustomizer customizer = new ReferenceNullTypeOpenApiCustomizer();

    @Test
    void 参照に並ぶnull型をanyOfのnull分岐へ包み説明は参照側に残す() throws Exception {
        var api = resolvedApi(Holder.class);
        var before = json(api).path("components").path("schemas");
        // 前提: swagger-core 2.2.47 の 3.1 変換は参照に type:null を並べる（壊れた入力が実際に出ること）。
        assertThat(property(before, "Holder", "child").path("$ref").asText()).isEqualTo("#/components/schemas/Child");
        assertThat(property(before, "Holder", "child").path("type").asText()).isEqualTo("null");

        customizer.customise(api);
        var after = json(api).path("components").path("schemas");
        var child = property(after, "Holder", "child");
        assertThat(child.fieldNames()).toIterable().containsExactly("anyOf");
        assertThat(child.path("anyOf").get(0).path("$ref").asText()).isEqualTo("#/components/schemas/Child");
        assertThat(child.path("anyOf").get(0).has("type")).isFalse();
        assertThat(child.path("anyOf").get(0).path("description").asText()).isEqualTo("子。無ければ null");
        assertNullOnly(child.path("anyOf").get(1));
        assertThat(child.path("anyOf").size()).isEqualTo(2);
        // null を許さない参照・参照先・他のプロパティは変えない。
        assertThat(property(after, "Holder", "required")).isEqualTo(property(before, "Holder", "required"));
        assertThat(property(after, "Holder", "name")).isEqualTo(property(before, "Holder", "name"));
        assertThat(after.path("Child")).isEqualTo(before.path("Child"));
        assertThat(after.path("Holder").path("required")).isEqualTo(before.path("Holder").path("required"));
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void anyOf要素の参照からnull型を外しnull分岐が無ければ足す() throws Exception {
        Schema withNullBranch = new Schema<>();
        withNullBranch.setAnyOf(List.of(brokenRef("A"), nullSchema()));
        Schema withoutNullBranch = new Schema<>();
        withoutNullBranch.setOneOf(List.of(brokenRef("B")));
        Schema arrayOfBroken = new Schema<>().types(Set.of("array"));
        arrayOfBroken.setItems(brokenRef("C"));
        Schema holder = new Schema<>().types(Set.of("object"));
        holder.addProperty("a", withNullBranch);
        holder.addProperty("b", withoutNullBranch);
        holder.addProperty("c", arrayOfBroken);
        var api = new OpenAPI().openapi("3.1.0").components(new Components().addSchemas("Manual", holder));

        customizer.customise(api);
        var manual = json(api).path("components").path("schemas").path("Manual").path("properties");
        assertThat(manual.path("a").path("anyOf").size()).isEqualTo(2);
        assertThat(manual.path("a").path("anyOf").get(0).toString()).isEqualTo("{\"$ref\":\"#/components/schemas/A\"}");
        assertNullOnly(manual.path("a").path("anyOf").get(1));
        assertThat(manual.path("b").path("oneOf").size()).isEqualTo(2);
        assertThat(manual.path("b").path("oneOf").get(0).toString()).isEqualTo("{\"$ref\":\"#/components/schemas/B\"}");
        assertNullOnly(manual.path("b").path("oneOf").get(1));
        assertThat(manual.path("c").path("items").path("anyOf").get(0).toString())
                .isEqualTo("{\"$ref\":\"#/components/schemas/C\"}");
        assertNullOnly(manual.path("c").path("items").path("anyOf").get(1));
    }

    @Test
    void 二回かけても結果は変わらずOAS30は変えない() throws Exception {
        var api = resolvedApi(Holder.class, SelfAwardResult.class, RanchState.class);
        customizer.customise(api);
        String first = Json31.mapper().writeValueAsString(api);
        customizer.customise(api);
        assertThat(Json31.mapper().writeValueAsString(api)).isEqualTo(first);

        var older = resolvedApi(Holder.class).openapi("3.0.3");
        String before = Json.mapper().writeValueAsString(older);
        customizer.customise(older);
        assertThat(Json.mapper().writeValueAsString(older)).isEqualTo(before);
    }

    @Test
    void 牧場とチームポイントの個別customizerと前後どちらで重ねても同じ結果で参照にnull型が残らない() throws Exception {
        Class<?>[] roots = {Holder.class, SelfAwardResult.class, OperationCatalog.class, RanchState.class,
                HatchResponse.class};
        List<OpenApiCustomizer> domain = List.of(new LoyaltyOpenApiNullableCustomizer(),
                new RanchOpenApiNullableCustomizer());

        var globalFirst = resolvedApi(roots);
        customizer.customise(globalFirst);
        domain.forEach(c -> c.customise(globalFirst));
        var globalLast = resolvedApi(roots);
        domain.forEach(c -> c.customise(globalLast));
        customizer.customise(globalLast);

        assertThat(json(globalFirst)).isEqualTo(json(globalLast));
        assertThat(brokenReferences(json(globalLast))).isZero();
        var schemas = json(globalLast).path("components").path("schemas");
        var request = property(schemas, "LoyaltySelfAwardResult", "request");
        assertThat(request.path("anyOf").size()).isEqualTo(2);
        assertThat(request.path("anyOf").get(0).toString())
                .isEqualTo("{\"$ref\":\"#/components/schemas/LoyaltyAwardRequestResponse\"}");
        assertNullOnly(request.path("anyOf").get(1));
        var owner = property(schemas, "RanchState", "owner");
        assertThat(owner.path("anyOf").size()).isEqualTo(2);
        assertNullOnly(owner.path("anyOf").get(1));
    }

    private static int brokenReferences(JsonNode node) {
        int count = node.isObject() && node.has("$ref") && (node.has("type") || node.has("types")) ? 1 : 0;
        for (JsonNode child : node) count += brokenReferences(child);
        return count;
    }

    private static Schema<?> brokenRef(String name) {
        return new Schema<>().$ref("#/components/schemas/" + name).types(Set.of("null"));
    }

    private static Schema<?> nullSchema() {
        return new Schema<>().types(Set.of("null"));
    }

    private static OpenAPI resolvedApi(Class<?>... roots) {
        // singleton converter の設定を変えず、この試験専用の実 3.1 converter を使う。
        var converters = new ModelConverters(true);
        var components = new Components();
        for (Class<?> root : roots) converters.readAll(root).forEach(components::addSchemas);
        return new OpenAPI().openapi("3.1.0").components(components);
    }

    private static JsonNode json(OpenAPI api) throws Exception {
        return Json31.mapper().readTree(Json31.mapper().writeValueAsString(api));
    }

    private static JsonNode property(JsonNode schemas, String schema, String name) {
        var property = schemas.path(schema).path("properties").path(name);
        assertThat(property.isMissingNode()).as("実生成property %s.%s", schema, name).isFalse();
        return property;
    }

    private static void assertNullOnly(JsonNode branch) {
        assertThat(branch.fieldNames()).toIterable().containsExactly("type");
        assertThat(branch.path("type").asText()).isEqualTo("null");
    }

    record Child(String value) { }

    record Holder(
            @io.swagger.v3.oas.annotations.media.Schema(nullable = true, description = "子。無ければ null") Child child,
            Child required,
            String name) { }
}
