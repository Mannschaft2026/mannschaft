package com.mannschaft.app.inbox.dto;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import org.junit.jupiter.api.Test;

/** InboxSummaryResponse の 3 件数マップが OpenAPI 上 required であることを検査する。 */
class InboxSummaryResponseSchemaTest {

    @Test
    void 三つの件数マップと全件でない印が必須として宣言される() {
        var resolved = ModelConverters.getInstance()
                .resolveAsResolvedSchema(new AnnotatedType(InboxSummaryResponse.class).resolveAsRef(true));
        var schema = resolved.referencedSchemas.get("InboxSummaryResponse");

        assertThat(schema.getRequired()).containsExactlyInAnyOrder(
                "byState", "byPriority", "bySourceType", "truncated");
    }
}
