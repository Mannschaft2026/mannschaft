package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.HeaderKind;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ExtendedScopeViewOpenApiCustomizer} の単体試験（陣 A4-7 T0・S0）。
 * 一覧の対象操作にだけ、応答ヘッダ・要求ヘッダ（required の有無）・400／409 を書く。Controller には注釈を足さない。
 */
@DisplayName("ExtendedScopeViewOpenApiCustomizer（A4-7 T0 / S0）")
class ExtendedScopeViewOpenApiCustomizerTest {

    private static final String HEADER = "X-Extended-Scope-View";

    private static Operation op(String... codes) {
        Operation operation = new Operation();
        ApiResponses responses = new ApiResponses();
        for (String code : codes) {
            responses.addApiResponse(code, new ApiResponse().description("既存 " + code));
        }
        operation.setResponses(responses);
        return operation;
    }

    /** 照合導入済み（matchWired=true）の書き込みを含む一覧。 */
    private static ExtendedScopeViewOpenApiCustomizer wiredCustomizer() {
        return new ExtendedScopeViewOpenApiCustomizer(java.util.List.of(
                new ExtendedScopeViewTargets.Target("GET", "/api/v1/permissions", HeaderKind.RESPONSE_ONLY),
                new ExtendedScopeViewTargets.Target("GET", "/api/v1/teams/{}/permission-groups", HeaderKind.RESPONSE_ONLY),
                new ExtendedScopeViewTargets.Target("POST", "/api/v1/teams/{}/permission-groups", HeaderKind.OPTIONAL, true),
                new ExtendedScopeViewTargets.Target("PUT", "/api/v1/admin/member-permissions", HeaderKind.OPTIONAL, true)));
    }

    private static OpenAPI sample() {
        Paths paths = new Paths();
        paths.addPathItem("/api/v1/permissions", new PathItem().get(op("200")));
        paths.addPathItem("/api/v1/teams/{teamSlug}/permission-groups",
                new PathItem().get(op("200")).post(op("201", "400")));
        paths.addPathItem("/api/v1/admin/member-permissions", new PathItem().put(op("200", "409")));
        paths.addPathItem("/api/v1/notification-settings", new PathItem().get(op("200")));
        return new OpenAPI().paths(paths);
    }

    @Test
    @DisplayName("対象の GET: 2xx の応答に X-Extended-Scope-View ヘッダ（OPEN／CLOSED）を書く。要求ヘッダは書かない")
    void 対象のGET() {
        OpenAPI api = sample();
        wiredCustomizer().customise(api);

        Operation get = api.getPaths().get("/api/v1/permissions").getGet();
        assertThat(get.getResponses().get("200").getHeaders()).containsKey(HEADER);
        assertThat(get.getResponses().get("200").getHeaders().get(HEADER).getSchema().getEnum())
                .containsExactly("OPEN", "CLOSED");
        assertThat(get.getParameters()).isNull();
        assertThat(get.getResponses()).doesNotContainKeys("400", "409");
    }

    @Test
    @DisplayName("対象の書き込み（OPTIONAL）: 任意の要求ヘッダ・応答ヘッダ・400／409 を書く。既存の 400 は残して追記する")
    void 対象の書き込み() {
        OpenAPI api = sample();
        wiredCustomizer().customise(api);

        Operation post = api.getPaths().get("/api/v1/teams/{teamSlug}/permission-groups").getPost();
        Parameter header = post.getParameters().stream()
                .filter(p -> HEADER.equals(p.getName())).findFirst().orElseThrow();
        assertThat(header.getIn()).isEqualTo("header");
        assertThat(header.getRequired()).isFalse();
        assertThat(post.getResponses().get("201").getHeaders()).containsKey(HEADER);
        assertThat(post.getResponses().get("400").getDescription())
                .startsWith("既存 400").contains("FEATURE_GATE_003");
        assertThat(post.getResponses().get("409").getDescription()).contains("FEATURE_GATE_002");
        // GET は同じパスでも要求ヘッダを持たない
        Operation get = api.getPaths().get("/api/v1/teams/{teamSlug}/permission-groups").getGet();
        assertThat(get.getParameters()).isNull();
        assertThat(get.getResponses().get("200").getHeaders()).containsKey(HEADER);

        Operation put = api.getPaths().get("/api/v1/admin/member-permissions").getPut();
        assertThat(put.getResponses().get("409").getDescription()).startsWith("既存 409").contains("FEATURE_GATE_002");
        assertThat(put.getResponses().get("400").getDescription()).contains("FEATURE_GATE_003");
    }

    @Test
    @DisplayName("照合を導入していない書き込み（matchWired=false）には、応答ヘッダだけを書き、要求ヘッダと 400・409 は書かない")
    void 未導入の書き込みは契約を出さない() {
        OpenAPI api = sample();
        new ExtendedScopeViewOpenApiCustomizer(java.util.List.of(
                new ExtendedScopeViewTargets.Target("POST", "/api/v1/teams/{}/permission-groups", HeaderKind.OPTIONAL),
                new ExtendedScopeViewTargets.Target("PUT", "/api/v1/admin/member-permissions", HeaderKind.OPTIONAL)))
                .customise(api);

        Operation post = api.getPaths().get("/api/v1/teams/{teamSlug}/permission-groups").getPost();
        assertThat(post.getParameters()).isNull();
        assertThat(post.getResponses().get("201").getHeaders()).containsKey(HEADER);
        assertThat(post.getResponses().get("400").getDescription()).isEqualTo("既存 400");
        Operation put = api.getPaths().get("/api/v1/admin/member-permissions").getPut();
        assertThat(put.getParameters()).isNull();
        assertThat(put.getResponses().get("409").getDescription()).isEqualTo("既存 409");
        assertThat(put.getResponses()).doesNotContainKey("400");
    }

    @Test
    @DisplayName("対象外の操作には何も書かない。再実行しても重複しない")
    void 対象外と冪等() {
        OpenAPI api = sample();
        ExtendedScopeViewOpenApiCustomizer customizer = wiredCustomizer();
        customizer.customise(api);
        customizer.customise(api);

        Operation other = api.getPaths().get("/api/v1/notification-settings").getGet();
        assertThat(other.getResponses().get("200").getHeaders()).isNull();
        assertThat(other.getParameters()).isNull();

        Operation post = api.getPaths().get("/api/v1/teams/{teamSlug}/permission-groups").getPost();
        assertThat(post.getParameters().stream().filter(p -> HEADER.equals(p.getName()))).hasSize(1);
        assertThat(post.getResponses().get("400").getDescription().split("FEATURE_GATE_003", -1)).hasSize(2);
    }

    @Test
    @DisplayName("REQUIRED の区分なら要求ヘッダは required=true（T3b＋T11 で一覧の区分を変えれば追従する）")
    void 必須の区分() {
        OpenAPI api = new OpenAPI().paths(new Paths().addPathItem("/x", new PathItem().put(op("200"))));
        new ExtendedScopeViewOpenApiCustomizer(java.util.List.of(
                new ExtendedScopeViewTargets.Target("PUT", "/x", HeaderKind.REQUIRED, true))).customise(api);
        Parameter header = api.getPaths().get("/x").getPut().getParameters().get(0);
        assertThat(header.getRequired()).isTrue();
    }

    @Test
    @DisplayName("生成物 docs/openapi.json: 一覧の全操作に応答ヘッダがあり、書き込みには要求ヘッダがある（再生成漏れの検出）")
    void 生成物に反映されている() throws Exception {
        Path file = java.nio.file.Paths.get("..", "docs", "openapi.json");
        assertThat(Files.isRegularFile(file)).as("docs/openapi.json が見つからない: " + file.toAbsolutePath()).isTrue();
        JsonNode root = new ObjectMapper().readTree(Files.readString(file));
        JsonNode paths = root.get("paths");
        for (ExtendedScopeViewTargets.Target target : ExtendedScopeViewTargets.all()) {
            JsonNode operation = findOperation(paths, target);
            assertThat(operation).as("openapi.json に操作が無い: %s %s", target.method(), target.pathPattern()).isNotNull();
            boolean hasResponseHeader = false;
            Iterator<String> codes = operation.get("responses").fieldNames();
            while (codes.hasNext()) {
                String code = codes.next();
                if (code.startsWith("2") && operation.get("responses").get(code).path("headers").has(HEADER)) {
                    hasResponseHeader = true;
                }
            }
            assertThat(hasResponseHeader).as("応答ヘッダ: %s %s", target.method(), target.pathPattern()).isTrue();
            boolean hasRequestHeader = false;
            for (JsonNode parameter : operation.path("parameters")) {
                if ("header".equals(parameter.path("in").asText()) && HEADER.equals(parameter.path("name").asText())) {
                    hasRequestHeader = true;
                    assertThat(parameter.path("required").asBoolean(false))
                            .isEqualTo(target.kind() == HeaderKind.REQUIRED);
                }
            }
            assertThat(hasRequestHeader).as("要求ヘッダ: %s %s", target.method(), target.pathPattern())
                    .isEqualTo(target.kind() != HeaderKind.RESPONSE_ONLY && target.matchWired());
        }
    }

    private static JsonNode findOperation(JsonNode paths, ExtendedScopeViewTargets.Target target) {
        Iterator<String> names = paths.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (ExtendedScopeViewTargets.normalize(name).equals(target.pathPattern())) {
                JsonNode op = paths.get(name).get(target.method().toLowerCase(java.util.Locale.ROOT));
                if (op != null) {
                    return op;
                }
            }
        }
        return null;
    }
}
