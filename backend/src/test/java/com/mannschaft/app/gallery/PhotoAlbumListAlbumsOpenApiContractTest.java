package com.mannschaft.app.gallery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-2357 SG5: アルバム一覧の契約（排他・境界・切り詰め）が、コミット済みの {@code docs/openapi.json}
 * （= FE の生成型の源）に書かれていること。BE の注釈だけ直して再生成を忘れると、FE は古い契約を見続けるため。
 */
@DisplayName("アルバム一覧の OpenAPI 契約（CMP-261217-2357 SG5）")
class PhotoAlbumListAlbumsOpenApiContractTest {

    private static JsonNode operation;

    @BeforeAll
    static void load() throws IOException {
        Path file = Paths.get("..", "docs", "openapi.json");
        JsonNode root = new ObjectMapper().readTree(Files.readString(file));
        operation = root.path("paths").path("/api/v1/gallery/albums").path("get");
        assertThat(operation.isMissingNode()).as("GET /api/v1/gallery/albums が openapi.json にある").isFalse();
    }

    private static JsonNode parameter(String name) {
        for (JsonNode p : operation.path("parameters")) {
            if (name.equals(p.path("name").asText())) {
                return p;
            }
        }
        throw new AssertionError("パラメータ " + name + " が無い");
    }

    @Test
    @DisplayName("page は minimum=0、size は minimum=1 で maximum は無い（100 超は拒否でなく切り詰めのため）")
    void pageとsizeの境界が書かれている() {
        assertThat(parameter("page").path("schema").path("minimum").asInt(-99)).isZero();
        assertThat(parameter("size").path("schema").path("minimum").asInt(-99)).isEqualTo(1);
        assertThat(parameter("size").path("schema").has("maximum")).as("maximum を付けると入力検証するクライアントが切り詰めに到達できない").isFalse();
    }

    @Test
    @DisplayName("説明に、teamId・organizationId の排他、400、100 件への切り詰め、meta.total が書かれている")
    void 排他と切り詰めが説明されている() {
        String d = operation.path("description").asText();
        assertThat(d).contains("teamId").contains("organizationId").contains("両方").contains("COMMON_001");
        assertThat(d).contains("100").contains("切り詰め").contains("meta.total");
        assertThat(operation.path("responses").has("400")).as("400 応答が宣言されている").isTrue();
        assertThat(parameter("teamId").path("description").asText()).contains("organizationId");
        assertThat(parameter("organizationId").path("description").asText()).contains("teamId");
    }
}
