package com.mannschaft.app.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code $ref} に null 型が並んだ schema を、OAS 3.1 の null 分岐（{@code anyOf: [{$ref}, {type: "null"}]}）へそろえる。
 *
 * <p><b>根本原因:</b> swagger-core 2.2.47（springdoc 2.8.17）の OAS 3.1 変換は {@code @Schema(nullable = true)} を
 * 元 schema の {@code types} へ {@code "null"} として足す。参照プロパティでは
 * {@code {"$ref": X, "type": "null"}} になり、「X に合い、かつ null」というどの値も通らない契約になる。
 * anyOf の要素の中の参照にも同じ {@code type: null} が付く。</p>
 *
 * <p><b>規則:</b></p>
 * <ul>
 *   <li>anyOf / oneOf の要素でない参照: null 型を外し、元の schema（説明を含む）を第1分岐、
 *       {@code {type: "null"}} を第2分岐とする anyOf で包む。</li>
 *   <li>anyOf / oneOf の要素の参照: null 型を外す。同じ並びに null 分岐が無ければ足す。</li>
 * </ul>
 * <p>変換後は「参照に null 型が並ぶ schema」が残らないため、何度かけても結果は変わらない（冪等）。
 * 牧場・チームポイント等の個別 customizer は「anyOf に null 分岐があるか」で変換済みを判定するので、
 * この customizer との前後は問わない。OAS 3.0 の文書は {@code nullable} を使うため対象外。</p>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
public final class ReferenceNullTypeOpenApiCustomizer implements OpenApiCustomizer {

    private static final String NULL_TYPE = "null";

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi.getOpenapi() == null || !openApi.getOpenapi().startsWith("3.1.")) return;
        if (openApi.getComponents() != null) {
            fixMap(openApi.getComponents().getSchemas());
            if (openApi.getComponents().getParameters() != null) {
                openApi.getComponents().getParameters().values().forEach(this::fixParameter);
            }
            if (openApi.getComponents().getResponses() != null) {
                openApi.getComponents().getResponses().values().forEach(this::fixResponse);
            }
            if (openApi.getComponents().getRequestBodies() != null) {
                openApi.getComponents().getRequestBodies().values().forEach(body -> fixContent(body.getContent()));
            }
        }
        if (openApi.getPaths() != null) {
            for (PathItem path : openApi.getPaths().values()) {
                if (path.getParameters() != null) path.getParameters().forEach(this::fixParameter);
                for (Operation operation : path.readOperations()) fixOperation(operation);
            }
        }
    }

    private void fixOperation(Operation operation) {
        if (operation.getParameters() != null) operation.getParameters().forEach(this::fixParameter);
        if (operation.getRequestBody() != null) fixContent(operation.getRequestBody().getContent());
        if (operation.getResponses() != null) operation.getResponses().values().forEach(this::fixResponse);
    }

    private void fixParameter(Parameter parameter) {
        if (parameter == null) return;
        parameter.setSchema(fix(parameter.getSchema()));
        fixContent(parameter.getContent());
    }

    private void fixResponse(ApiResponse response) {
        if (response == null) return;
        fixContent(response.getContent());
        if (response.getHeaders() != null) {
            for (Header header : response.getHeaders().values()) {
                if (header == null) continue;
                header.setSchema(fix(header.getSchema()));
                fixContent(header.getContent());
            }
        }
    }

    private void fixContent(Content content) {
        if (content == null) return;
        for (MediaType mediaType : content.values()) {
            if (mediaType != null) mediaType.setSchema(fix(mediaType.getSchema()));
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void fixMap(Map<String, Schema> schemas) {
        if (schemas == null) return;
        schemas.replaceAll((name, schema) -> fix(schema));
    }

    /** 子を直したうえで、自身が null 型付きの参照なら anyOf で包んだ schema を返す。 */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private Schema fix(Schema schema) {
        if (schema == null) return null;
        fixChildren(schema);
        if (schema.get$ref() == null || !hasNullType(schema)) return schema;
        removeNullType(schema);
        Schema nullable = new Schema<>();
        nullable.addAnyOfItem(schema);
        nullable.addAnyOfItem(nullBranch());
        return nullable;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void fixChildren(Schema schema) {
        fixMap(schema.getProperties());
        fixMap(schema.getPatternProperties());
        if (schema.getItems() != null) schema.setItems(fix(schema.getItems()));
        if (schema.getAdditionalProperties() instanceof Schema additional) {
            schema.setAdditionalProperties(fix(additional));
        }
        if (schema.getNot() != null) schema.setNot(fix(schema.getNot()));
        if (schema.getAllOf() != null) schema.setAllOf(fixEach(schema.getAllOf()));
        if (schema.getPrefixItems() != null) schema.setPrefixItems(fixEach(schema.getPrefixItems()));
        if (schema.getAnyOf() != null) schema.setAnyOf(fixUnion(schema.getAnyOf()));
        if (schema.getOneOf() != null) schema.setOneOf(fixUnion(schema.getOneOf()));
    }

    @SuppressWarnings("rawtypes")
    private List<Schema> fixEach(List<Schema> schemas) {
        List<Schema> fixed = new ArrayList<>(schemas.size());
        for (Schema schema : schemas) fixed.add(fix(schema));
        return fixed;
    }

    /** 選択肢の並びでは包まずに null 型を外し、null 分岐が無ければ並びへ足す。 */
    @SuppressWarnings("rawtypes")
    private List<Schema> fixUnion(List<Schema> branches) {
        List<Schema> fixed = new ArrayList<>(branches.size() + 1);
        boolean needsNullBranch = false;
        for (Schema branch : branches) {
            if (branch != null && branch.get$ref() != null && hasNullType(branch)) {
                fixChildren(branch);
                removeNullType(branch);
                needsNullBranch = true;
                fixed.add(branch);
            } else {
                fixed.add(fix(branch));
            }
        }
        if (needsNullBranch && fixed.stream().noneMatch(ReferenceNullTypeOpenApiCustomizer::isNullBranch)) {
            fixed.add(nullBranch());
        }
        return fixed;
    }

    private static boolean hasNullType(Schema<?> schema) {
        return NULL_TYPE.equals(schema.getType())
                || (schema.getTypes() != null && schema.getTypes().contains(NULL_TYPE));
    }

    private static void removeNullType(Schema<?> schema) {
        if (NULL_TYPE.equals(schema.getType())) schema.setType(null);
        if (schema.getTypes() == null || !schema.getTypes().contains(NULL_TYPE)) return;
        Set<String> types = new LinkedHashSet<>(schema.getTypes());
        types.remove(NULL_TYPE);
        schema.setTypes(types.isEmpty() ? null : types);
    }

    private static boolean isNullBranch(Schema<?> schema) {
        return schema != null && schema.get$ref() == null && (Set.of(NULL_TYPE).equals(schema.getTypes())
                || (schema.getTypes() == null && NULL_TYPE.equals(schema.getType())));
    }

    private static Schema<?> nullBranch() {
        return new Schema<>().types(Set.of(NULL_TYPE));
    }
}
