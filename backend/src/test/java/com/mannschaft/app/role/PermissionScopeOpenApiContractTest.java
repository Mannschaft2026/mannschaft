package com.mannschaft.app.role;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 陣 A4-7 T3a の OpenAPI 契約（生成物 {@code docs/openapi.json} を読む）。
 * <ul>
 *   <li>AC-7: 既定権限の更新は 2〜3 件（閉鎖中は 2 件、開放中は 3 件の完全指定）。minItems 2・maxItems 3。</li>
 *   <li>権限グループの応答に {@code restrictedByExtendedScope}（真偽値）がある。</li>
 *   <li>照合を入れた書き込み（例: 既定権限の PUT・単件割当）に、任意の要求ヘッダと 400・409 が載る。</li>
 * </ul>
 */
@DisplayName("権限の閉鎖の OpenAPI 契約（A4-7 T3a）")
class PermissionScopeOpenApiContractTest {

    private static JsonNode document;

    @BeforeAll
    static void load() throws Exception {
        document = new ObjectMapper().readTree(Files.readString(Path.of("../docs/openapi.json")));
    }

    @Test
    @DisplayName("MemberPermissionUpdateRequest.permissions は minItems 2・maxItems 3")
    void 既定権限は2件から3件() {
        JsonNode permissions = document.at("/components/schemas/MemberPermissionUpdateRequest/properties/permissions");
        assertThat(permissions.path("minItems").asInt()).isEqualTo(2);
        assertThat(permissions.path("maxItems").asInt()).isEqualTo(3);
    }

    @Test
    @DisplayName("PermissionGroupResponse に restrictedByExtendedScope（boolean）がある")
    void 制限の印() {
        assertThat(document.at("/components/schemas/PermissionGroupResponse/properties/restrictedByExtendedScope/type")
                .asText()).isEqualTo("boolean");
    }

    @Test
    @DisplayName("PermissionGroupResponse に retainedByExtendedScope（文字列の配列）がある（閉鎖中に外せない範囲外の権限名）")
    void 外せない権限名() {
        assertThat(document.at("/components/schemas/PermissionGroupResponse/properties/retainedByExtendedScope/type")
                .asText()).isEqualTo("array");
        assertThat(document.at("/components/schemas/PermissionGroupResponse/properties/retainedByExtendedScope/items/type")
                .asText()).isEqualTo("string");
    }

    @Test
    @DisplayName("照合を入れた書き込み（既定権限の PUT・単件割当・解除）に、任意の要求ヘッダと 409 が載る")
    void 照合の契約() {
        for (String[] op : new String[][]{
                {"/api/v1/admin/member-permissions", "put"},
                {"/api/v1/admin/permission-groups/{id}/assign/{userId}", "patch"},
                {"/api/v1/admin/permission-groups/{id}/unassign/{userId}", "patch"}}) {
            JsonNode operation = document.path("paths").path(op[0]).path(op[1]);
            assertThat(operation.isMissingNode()).as(op[0]).isFalse();
            boolean hasHeader = false;
            for (JsonNode p : operation.path("parameters")) {
                if ("X-Extended-Scope-View".equals(p.path("name").asText()) && "header".equals(p.path("in").asText())) {
                    hasHeader = true;
                    assertThat(p.path("required").asBoolean(false)).as("T3a 段階では任意").isFalse();
                }
            }
            assertThat(hasHeader).as(op[0] + " の要求ヘッダ").isTrue();
            assertThat(operation.path("responses").has("409")).as(op[0] + " の 409").isTrue();
        }
    }
}
