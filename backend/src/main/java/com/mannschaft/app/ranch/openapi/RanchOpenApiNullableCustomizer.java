package com.mannschaft.app.ranch.openapi;

import com.mannschaft.app.ranch.dto.AssignmentSummary;
import com.mannschaft.app.diagnosis.dto.PendingDiagnosisSessionResponse;
import com.mannschaft.app.ranch.dto.DinosaurSummary;
import com.mannschaft.app.ranch.dto.EggSummary;
import com.mannschaft.app.ranch.dto.HatchResponse;
import com.mannschaft.app.ranch.dto.RanchRecord;
import com.mannschaft.app.ranch.dto.RanchState;
import com.mannschaft.app.ranch.dto.RoomSlotSummary;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.models.OpenAPI;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 牧場・診断の明示nullableだけをOAS3.1のnull分岐へ変換し、参照先自体は変更しない。 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
public final class RanchOpenApiNullableCustomizer implements OpenApiCustomizer {
    private static final List<Class<?>> OWNED_RECORDS = List.of(RanchState.class, HatchResponse.class,
            DinosaurSummary.class, AssignmentSummary.class, EggSummary.class, RanchRecord.class,
            RoomSlotSummary.class, PendingDiagnosisSessionResponse.class);

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi.getOpenapi() == null || !openApi.getOpenapi().startsWith("3.1.")
                || openApi.getComponents() == null || openApi.getComponents().getSchemas() == null) return;
        for (Class<?> record : OWNED_RECORDS) {
            io.swagger.v3.oas.models.media.Schema<?> schema =
                    openApi.getComponents().getSchemas().get(record.getSimpleName());
            if (schema == null || schema.getProperties() == null) continue;
            for (var component : record.getRecordComponents()) {
                Schema annotation = component.getAccessor().getAnnotation(Schema.class);
                if (annotation == null || !annotation.nullable()) continue;
                var original = schema.getProperties().get(component.getName());
                if (original == null || hasNullBranch(original)) continue;
                // swagger-core 2.2.47以降の3.1 converterはnullableを元schemaのtypesへ"null"として足す。
                // $refでは{"$ref":..,"type":"null"}（参照先かつnullの積＝実質充足不能）になるため、
                // null型は元分岐から外し、元の$ref/type/enum/formatを別分岐に保つ。
                withoutNullType(original);
                var nullable = new io.swagger.v3.oas.models.media.Schema<>();
                nullable.addAnyOfItem(original);
                nullable.addAnyOfItem(new io.swagger.v3.oas.models.media.Schema<>().types(Set.of("null")));
                schema.addProperty(component.getName(), nullable);
            }
        }
    }

    private static void withoutNullType(io.swagger.v3.oas.models.media.Schema<?> schema) {
        if (schema.getTypes() == null || !schema.getTypes().contains("null")) return;
        Set<String> types = new LinkedHashSet<>(schema.getTypes());
        types.remove("null");
        schema.setTypes(types.isEmpty() ? null : types);
    }

    /** 変換済み（anyOfにnull分岐がある）かだけを見る。types内の"null"は未変換の入力として扱う。 */
    private static boolean hasNullBranch(io.swagger.v3.oas.models.media.Schema<?> schema) {
        return schema.getAnyOf() != null && schema.getAnyOf().stream().anyMatch(branch ->
                branch.getTypes() != null && branch.getTypes().contains("null"));
    }
}
