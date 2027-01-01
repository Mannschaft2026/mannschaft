package com.mannschaft.app.webhook;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.webhook.service.ApiKeyService;
import com.mannschaft.app.webhook.service.IncomingWebhookService;
import com.mannschaft.app.webhook.service.WebhookEndpointService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave 2 トランシェ2A #4 webhook ドメイン API契約テスト（試練 / red 先行→出陣で green）。
 *
 * <p>対象: {@code com.mannschaft.app.webhook} 配下の4コントローラ
 * （ApiKey / WebhookEndpoint / IncomingWebhook / WebhookDelivery）。
 * 出陣前は全入口に認可が存在せず、
 * 誰でも他スコープの APIキー・Webhookシークレット・受信トークンを閲覧/操作できた（IDOR）。</p>
 *
 * <p>金型: {@code TeamAdvertiserScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} +
 * 実MySQL + 手動 SecurityContext）。Spring Security フィルタは無効化するが、越境403は
 * {@code AccessControlService.checkScopeAdminOnly} のアプリケーション層例外（{@code COMMON_002} → 403）
 * として発生するためフィルタ無効でも検証できる。未認証は {@code SecurityUtils.getCurrentUserId()} が
 * 投げる {@code COMMON_000} → 401 で検証する。</p>
 *
 * <p>4象限: 未認証(401) / 別スコープADMIN=BOLA攻撃者(403) / 対象スコープの非ADMINメンバー(403) /
 * 正当な対象スコープADMIN(成功)。entity由来scopeでの認可（★BOLA厳禁★）を、
 * path上のidのみでscopeパラメータを持たないrevoke/get/update/delete/retry系で重点検証する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("認可Wave2 #4 webhookドメイン API契約テスト（試練）")
class WebhookAuthzContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private WebhookEndpointService endpointService;

    @Autowired
    private IncomingWebhookService incomingWebhookService;

    @Autowired
    private ApiKeyService apiKeyService;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long adminAId;
    private Long adminBId;
    private Long memberAId;

    @BeforeEach
    void setUp() {
        insertRole("ADMIN", "管理者", 2);
        Long adminRoleId = roleId("ADMIN");

        adminAId = insertUser("w2webhook-team-a-admin@example.com");
        adminBId = insertUser("w2webhook-team-b-admin@example.com");
        memberAId = insertUser("w2webhook-team-a-member@example.com");

        teamAId = insertTeam("W2Webhook チームA");
        teamBId = insertTeam("W2Webhook チームB");

        insertUserRole(adminAId, adminRoleId, teamAId);
        insertUserRole(adminBId, adminRoleId, teamBId);
        insertMembership(memberAId, teamAId);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ApiKeyController / ApiKeyService
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ApiKeyController: APIキー発行・一覧・失効の認可")
    class ApiKeyAuthz {

        @Test
        @DisplayName("POST /api/api-keys: 未認証は401")
        void issueApiKey_未認証は401() throws Exception {
            mockMvc.perform(post("/api/api-keys")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issueApiKeyBody(teamAId))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("POST /api/api-keys: 対象スコープの非ADMINメンバーは403")
        void issueApiKey_非ADMINメンバーは403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/api-keys")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issueApiKeyBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /api/api-keys: 別スコープADMIN（BOLA攻撃者）が他チーム宛に発行しようとすると403")
        void issueApiKey_別スコープADMINは403() throws Exception {
            setAuthentication(adminBId);
            mockMvc.perform(post("/api/api-keys")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issueApiKeyBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /api/api-keys: 対象スコープの正当ADMINは201・rawKeyを1回だけ含む")
        void issueApiKey_正当ADMINは201() throws Exception {
            setAuthentication(adminAId);
            mockMvc.perform(post("/api/api-keys")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issueApiKeyBody(teamAId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.id").exists())
                    .andExpect(jsonPath("$.data.rawKey").isNotEmpty());
        }

        @Test
        @DisplayName("GET /api/api-keys: 別スコープADMINが他チームscopeIdを指定すると403")
        void listApiKeys_別スコープADMINは403() throws Exception {
            setAuthentication(adminBId);
            mockMvc.perform(get("/api/api-keys")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("GET /api/api-keys: 正当ADMINは200で一覧取得できる")
        void listApiKeys_正当ADMINは200() throws Exception {
            setAuthentication(adminAId);
            mockMvc.perform(get("/api/api-keys")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }

        @Test
        @DisplayName("DELETE /api/api-keys/{id}: pathにscopeパラメータが無くとも別スコープADMINは403（★BOLA厳禁★entity由来scopeで判定）")
        void revokeApiKey_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long apiKeyId = createApiKeyAndGetId(teamAId);

            // 攻撃者: teamBのADMIN。pathにscopeIdは無い（idのみ）が、entity由来でteamA所属と判定され403
            setAuthentication(adminBId);
            mockMvc.perform(delete("/api/api-keys/{id}", apiKeyId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("DELETE /api/api-keys/{id}: 正当ADMINは204")
        void revokeApiKey_正当ADMINは204() throws Exception {
            setAuthentication(adminAId);
            Long apiKeyId = createApiKeyAndGetId(teamAId);

            mockMvc.perform(delete("/api/api-keys/{id}", apiKeyId))
                    .andExpect(status().isNoContent());
        }

        private Long createApiKeyAndGetId(Long scopeId) throws Exception {
            String body = mockMvc.perform(post("/api/api-keys")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(issueApiKeyBody(scopeId))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            return objectMapper.readTree(body).path("data").path("id").asLong();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // IncomingWebhookController / IncomingWebhookService
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("IncomingWebhookController: 受信トークン発行・一覧・失効の認可＋生トークンマスク")
    class IncomingWebhookAuthz {

        @Test
        @DisplayName("POST /api/webhooks/incoming: 未認証は401")
        void createToken_未認証は401() throws Exception {
            mockMvc.perform(post("/api/webhooks/incoming")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createTokenBody(teamAId))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("POST /api/webhooks/incoming: 非ADMINメンバーは403")
        void createToken_非ADMINメンバーは403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/webhooks/incoming")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createTokenBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /api/webhooks/incoming: 別スコープADMINは403")
        void createToken_別スコープADMINは403() throws Exception {
            setAuthentication(adminBId);
            mockMvc.perform(post("/api/webhooks/incoming")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createTokenBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST→GET一覧: 発行直後は生token、一覧では平文露出せずマスクされる")
        void listTokens_一覧では生tokenがマスクされる() throws Exception {
            setAuthentication(adminAId);

            String createBody = mockMvc.perform(post("/api/webhooks/incoming")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createTokenBody(teamAId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.token").isNotEmpty())
                    .andReturn().getResponse().getContentAsString();
            String rawToken = objectMapper.readTree(createBody).path("data").path("token").asText();

            String listBody = mockMvc.perform(get("/api/webhooks/incoming")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            String listedToken = objectMapper.readTree(listBody).path("data").get(0).path("token").asText();

            org.assertj.core.api.Assertions.assertThat(listedToken)
                    .as("一覧のtokenは生の平文と一致してはならない（マスク必須）")
                    .isNotEqualTo(rawToken);
            org.assertj.core.api.Assertions.assertThat(listedToken).contains("*");
        }

        @Test
        @DisplayName("GET /api/webhooks/incoming: 別スコープADMINは403")
        void listTokens_別スコープADMINは403() throws Exception {
            setAuthentication(adminBId);
            mockMvc.perform(get("/api/webhooks/incoming")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("DELETE /api/webhooks/incoming/{id}: pathにscopeが無くとも別スコープADMINはentity由来scopeで403")
        void revokeToken_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long tokenId = createTokenAndGetId(teamAId);

            setAuthentication(adminBId);
            mockMvc.perform(delete("/api/webhooks/incoming/{id}", tokenId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("DELETE /api/webhooks/incoming/{id}: 正当ADMINは204")
        void revokeToken_正当ADMINは204() throws Exception {
            setAuthentication(adminAId);
            Long tokenId = createTokenAndGetId(teamAId);

            mockMvc.perform(delete("/api/webhooks/incoming/{id}", tokenId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("POST /api/v1/webhooks/incoming/{token}: 受信エンドポイントは意図どおり認証不要のまま（permitAll維持）")
        void processIncoming_公開受信は認証不要のまま維持される() throws Exception {
            setAuthentication(adminAId);
            Long tokenId = createTokenAndGetId(teamAId);
            String rawToken = tokenValueById(tokenId);

            // SecurityContextをクリアして完全未認証状態で受信APIを叩く
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/webhooks/incoming/{token}", rawToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isOk());
        }

        private Long createTokenAndGetId(Long scopeId) throws Exception {
            String body = mockMvc.perform(post("/api/webhooks/incoming")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createTokenBody(scopeId))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            return objectMapper.readTree(body).path("data").path("id").asLong();
        }

        private String tokenValueById(Long id) {
            return (String) em.createNativeQuery(
                            "SELECT token FROM incoming_webhook_tokens WHERE id = :id")
                    .setParameter("id", id)
                    .getSingleResult();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // WebhookEndpointController / WebhookEndpointService
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WebhookEndpointController: エンドポイント作成・取得・一覧・更新・削除の認可")
    class WebhookEndpointAuthz {

        @Test
        @DisplayName("POST /api/webhooks/endpoints: 未認証は401")
        void createEndpoint_未認証は401() throws Exception {
            mockMvc.perform(post("/api/webhooks/endpoints")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createEndpointBody(teamAId))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("POST /api/webhooks/endpoints: 非ADMINメンバーは403")
        void createEndpoint_非ADMINメンバーは403() throws Exception {
            setAuthentication(memberAId);
            mockMvc.perform(post("/api/webhooks/endpoints")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createEndpointBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /api/webhooks/endpoints: 別スコープADMINは403")
        void createEndpoint_別スコープADMINは403() throws Exception {
            setAuthentication(adminBId);
            mockMvc.perform(post("/api/webhooks/endpoints")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createEndpointBody(teamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /api/webhooks/endpoints: 正当ADMINは201でsigningSecretを1回だけ含む")
        void createEndpoint_正当ADMINは201() throws Exception {
            setAuthentication(adminAId);
            mockMvc.perform(post("/api/webhooks/endpoints")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createEndpointBody(teamAId))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.id").exists())
                    .andExpect(jsonPath("$.data.signingSecret").isNotEmpty());
        }

        @Test
        @DisplayName("GET /api/webhooks/endpoints/{id}: pathにscopeが無くとも別スコープADMINはentity由来scopeで403")
        void getEndpoint_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            setAuthentication(adminBId);
            mockMvc.perform(get("/api/webhooks/endpoints/{id}", endpointId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("GET /api/webhooks/endpoints/{id}: 正当ADMINは200・signingSecretは含まれない")
        void getEndpoint_正当ADMINは200でsigningSecret非露出() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            mockMvc.perform(get("/api/webhooks/endpoints/{id}", endpointId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(endpointId))
                    .andExpect(jsonPath("$.data.signingSecret").doesNotExist());
        }

        @Test
        @DisplayName("GET /api/webhooks/endpoints: 別スコープADMINは403")
        void listEndpoints_別スコープADMINは403() throws Exception {
            setAuthentication(adminBId);
            mockMvc.perform(get("/api/webhooks/endpoints")
                            .param("scopeType", "TEAM")
                            .param("scopeId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("PUT /api/webhooks/endpoints/{id}: 別スコープADMINはentity由来scopeで403")
        void updateEndpoint_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            setAuthentication(adminBId);
            Map<String, Object> update = new LinkedHashMap<>();
            update.put("name", "乗っ取り改称");
            mockMvc.perform(put("/api/webhooks/endpoints/{id}", endpointId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(update)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("PUT /api/webhooks/endpoints/{id}: 正当ADMINは200で更新できる")
        void updateEndpoint_正当ADMINは200() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            Map<String, Object> update = new LinkedHashMap<>();
            update.put("name", "更新後の名前");
            mockMvc.perform(put("/api/webhooks/endpoints/{id}", endpointId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(update)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.name").value("更新後の名前"));
        }

        @Test
        @DisplayName("DELETE /api/webhooks/endpoints/{id}: 別スコープADMINはentity由来scopeで403")
        void deleteEndpoint_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            setAuthentication(adminBId);
            mockMvc.perform(delete("/api/webhooks/endpoints/{id}", endpointId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("DELETE /api/webhooks/endpoints/{id}: 正当ADMINは204")
        void deleteEndpoint_正当ADMINは204() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            mockMvc.perform(delete("/api/webhooks/endpoints/{id}", endpointId))
                    .andExpect(status().isNoContent());
        }

        private Long createEndpointAndGetId(Long scopeId) throws Exception {
            String body = mockMvc.perform(post("/api/webhooks/endpoints")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createEndpointBody(scopeId))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            return objectMapper.readTree(body).path("data").path("id").asLong();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // WebhookDeliveryController / WebhookDeliveryService
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WebhookDeliveryController: 配信ログ一覧・再送の認可")
    class WebhookDeliveryAuthz {

        @Test
        @DisplayName("GET /api/webhooks/endpoints/{endpointId}/deliveries: 別スコープADMINはentity由来scopeで403")
        void listDeliveryLogs_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            setAuthentication(adminBId);
            mockMvc.perform(get("/api/webhooks/endpoints/{endpointId}/deliveries", endpointId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("GET /api/webhooks/endpoints/{endpointId}/deliveries: 正当ADMINは200")
        void listDeliveryLogs_正当ADMINは200() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);

            mockMvc.perform(get("/api/webhooks/endpoints/{endpointId}/deliveries", endpointId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }

        @Test
        @DisplayName("POST /api/webhooks/deliveries/{id}/retry: 別スコープADMINはentity由来scope(配信ログ→エンドポイント)で403")
        void retryDelivery_別スコープADMINはentity由来scopeで403() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);
            Long deliveryLogId = insertDeliveryLog(endpointId);

            setAuthentication(adminBId);
            mockMvc.perform(post("/api/webhooks/deliveries/{id}/retry", deliveryLogId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /api/webhooks/deliveries/{id}/retry: 正当ADMINは200")
        void retryDelivery_正当ADMINは200() throws Exception {
            setAuthentication(adminAId);
            Long endpointId = createEndpointAndGetId(teamAId);
            Long deliveryLogId = insertDeliveryLog(endpointId);

            mockMvc.perform(post("/api/webhooks/deliveries/{id}/retry", deliveryLogId))
                    .andExpect(status().isOk());
        }

        private Long createEndpointAndGetId(Long scopeId) throws Exception {
            String body = mockMvc.perform(post("/api/webhooks/endpoints")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createEndpointBody(scopeId))))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            return objectMapper.readTree(body).path("data").path("id").asLong();
        }

        private Long insertDeliveryLog(Long endpointId) {
            em.createNativeQuery(
                            "INSERT INTO webhook_delivery_logs "
                                    + "(endpoint_id, event_type, event_id, request_payload, delivery_status, "
                                    + "retry_count, created_at, updated_at) "
                                    + "VALUES (:eid, 'TEST_EVENT', :evid, '{}', :status, 0, NOW(), NOW())")
                    .setParameter("eid", endpointId)
                    .setParameter("evid", java.util.UUID.randomUUID().toString())
                    .setParameter("status", DeliveryStatus.FAILED.name())
                    .executeUpdate();
            return ((Number) em.createNativeQuery(
                            "SELECT MAX(id) FROM webhook_delivery_logs WHERE endpoint_id = :eid")
                    .setParameter("eid", endpointId)
                    .getSingleResult()).longValue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一覧・取得・ログ・再送・再開の拒否（CMP-261225-1649）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("自動停止した宛先と失敗した配信ログ: 管理者以外には何も見せず、何も変えさせない")
    class DisabledEndpointAuthz {

        private Long endpointId;
        private Long deliveryLogId;

        /** フラグの行はロールバックで消えるが、キャッシュは残るため他のテストへ持ち越さない。 */
        @AfterEach
        void clearFlagCaches() {
            FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        }

        @BeforeEach
        void setUpDisabledEndpoint() {
            // 一覧の閉鎖フラグの403を、認可の403と取り違えないように開けておく
            FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_WEBHOOK_SYNC_ENABLED");
            em.createNativeQuery("INSERT INTO webhook_endpoints (scope_type, scope_id, name, url, signing_secret, "
                            + "is_active, timeout_ms, consecutive_failure_count, auto_disabled_at, created_by, "
                            + "version, created_at, updated_at) VALUES ('TEAM', :tid, '停止中', "
                            + "'https://203.0.113.10/hook', 'secret', 0, 5000, 10, NOW(6), :uid, 0, NOW(), NOW())")
                    .setParameter("tid", teamAId).setParameter("uid", adminAId).executeUpdate();
            endpointId = lastId("webhook_endpoints", "scope_id", teamAId);
            em.createNativeQuery("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, "
                            + "request_payload, delivery_status, retry_count, created_at, updated_at) "
                            + "VALUES (:eid, 'team.member.joined', UUID(), '{}', 'FAILED', 3, NOW(), NOW())")
                    .setParameter("eid", endpointId).executeUpdate();
            deliveryLogId = lastId("webhook_delivery_logs", "endpoint_id", endpointId);
            em.clear();
        }

        @Test
        @DisplayName("未認証は401、DEPUTY_ADMIN・一般メンバー・他チームの ADMIN・SYSTEM_ADMIN は403で、状態は変わらない")
        void 管理者以外は拒否される() throws Exception {
            SecurityContextHolder.clearContext();
            assertAllRejected(HttpStatus.UNAUTHORIZED);
            for (Long userId : List.of(insertDeputy("TEAM", teamAId), memberAId, adminBId, insertSystemAdmin())) {
                setAuthentication(userId);
                assertAllRejected(HttpStatus.FORBIDDEN);
            }
            em.clear();

            Object[] row = (Object[]) em.createNativeQuery("SELECT e.auto_disabled_at IS NOT NULL, "
                            + "e.consecutive_failure_count, l.delivery_status FROM webhook_endpoints e "
                            + "JOIN webhook_delivery_logs l ON l.endpoint_id = e.id WHERE e.id = :id")
                    .setParameter("id", endpointId).getSingleResult();
            assertThat(((Number) row[0]).intValue()).isEqualTo(1);
            assertThat(((Number) row[1]).intValue()).isEqualTo(10);
            assertThat(row[2]).isEqualTo("FAILED");
        }

        @Test
        @DisplayName("管理者以外の作成は、中身が不正でも403（種別の検査より認可が先）")
        void 種別の検査より認可が先() throws Exception {
            setAuthentication(adminBId);
            Map<String, Object> body = createEndpointBody(teamAId);
            body.put("eventTypes", List.of("team.post.published"));
            mockMvc.perform(json(post("/api/webhooks/endpoints"), body)).andExpect(status().isForbidden());
            mockMvc.perform(json(put("/api/webhooks/endpoints/{id}", endpointId),
                    Map.of("eventTypes", List.of("team.post.published")))).andExpect(status().isForbidden());
            mockMvc.perform(get("/api/webhooks/endpoints/{id}/deliveries", endpointId).param("size", "0"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("削除済みの宛先の再送は、ADMIN 以外（DEPUTY_ADMIN も）には404で、存在を知らせない")
        void 削除済みの宛先は管理者以外に404() throws Exception {
            em.createNativeQuery("UPDATE webhook_endpoints SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", endpointId).executeUpdate();
            for (Long userId : List.of(insertDeputy("TEAM", teamAId), memberAId, adminBId, insertSystemAdmin())) {
                setAuthentication(userId);
                mockMvc.perform(post("/api/webhooks/deliveries/{id}/retry", deliveryLogId))
                        .andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code").value("WEBHOOK_001"));
            }
        }

        private void assertAllRejected(HttpStatus expected) throws Exception {
            for (MockHttpServletRequestBuilder request : List.of(
                    get("/api/webhooks/endpoints").param("scopeType", "TEAM").param("scopeId", teamAId.toString()),
                    get("/api/webhooks/endpoints/{id}", endpointId),
                    json(put("/api/webhooks/endpoints/{id}", endpointId), Map.of("isActive", true)),
                    get("/api/webhooks/endpoints/{id}/deliveries", endpointId),
                    post("/api/webhooks/deliveries/{id}/retry", deliveryLogId))) {
                mockMvc.perform(request)
                        .andExpect(status().is(expected.value()))
                        .andExpect(jsonPath("$.data").doesNotExist());
            }
        }

    }

    // ═════════════════════════════════════════════════════════════════════
    // 4つの管理 API の全操作は ADMIN 本人だけ（CMP-261225-1649 PR②）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("送信 Webhook・配信ログ・受信 Webhook 管理・API キー管理の全操作: ADMIN 本人だけが使える")
    class AdminOnlyOperations {

        private static final List<String> TABLES = List.of(
                "webhook_endpoints", "webhook_delivery_logs", "incoming_webhook_tokens", "api_keys");

        @AfterEach
        void clearFlagCaches() {
            FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        }

        @ParameterizedTest
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("MANAGE_INTEGRATION を持つ DEPUTY_ADMIN・一般・部外者・他の ADMIN・SYSTEM_ADMIN（ADMIN 兼任も）は同じ403で、何も変わらない")
        void ADMIN本人以外は全操作が403(String scopeType) throws Exception {
            Fixture fixture = fixture(scopeType);
            Long systemAdmin = insertSystemAdmin();
            Long systemAdminWithAdminRole = insertSystemAdmin();
            insertScopeRole(systemAdminWithAdminRole, "ADMIN", scopeType, fixture.scopeId());
            Long member = insertUser("w2webhook-member-" + UUID.randomUUID() + "@example.com");
            MembershipTestHelper.insertMembership(em, member, ScopeType.valueOf(scopeType), fixture.scopeId(),
                    RoleKind.MEMBER);
            Map<String, Long> rejected = new LinkedHashMap<>();
            rejected.put("DEPUTY_ADMIN", insertDeputy(scopeType, fixture.scopeId()));
            rejected.put("一般", member);
            rejected.put("部外者", insertUser("w2webhook-outsider-" + UUID.randomUUID() + "@example.com"));
            rejected.put("別のチームの ADMIN", adminBId);
            rejected.put("SYSTEM_ADMIN", systemAdmin);
            rejected.put("ADMIN を兼ねる SYSTEM_ADMIN", systemAdminWithAdminRole);
            em.flush();
            em.clear();
            String before = snapshot();

            for (Map.Entry<String, Long> user : rejected.entrySet()) {
                setAuthentication(user.getValue());
                for (Map.Entry<String, MockHttpServletRequestBuilder> operation : operations(fixture).entrySet()) {
                    var response = mockMvc.perform(operation.getValue()).andReturn().getResponse();
                    assertThat(response.getStatus()).as(user.getKey() + " " + operation.getKey()).isEqualTo(403);
                    assertThat(objectMapper.readTree(response.getContentAsString()).at("/error/code").asText())
                            .as(user.getKey() + " " + operation.getKey()).isEqualTo("COMMON_002");
                }
            }
            em.flush();
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest
        @ValueSource(strings = {"TEAM", "ORGANIZATION"})
        @DisplayName("ADMIN 本人は全操作ができる")
        void ADMIN本人は全操作ができる(String scopeType) throws Exception {
            Fixture fixture = fixture(scopeType);
            Long admin = insertUser("w2webhook-admin-" + UUID.randomUUID() + "@example.com");
            insertScopeRole(admin, "ADMIN", scopeType, fixture.scopeId());
            em.flush();
            em.clear();
            setAuthentication(admin);
            for (Map.Entry<String, MockHttpServletRequestBuilder> operation : operations(fixture).entrySet()) {
                assertThat(mockMvc.perform(operation.getValue()).andReturn().getResponse().getStatus())
                        .as(operation.getKey()).isBetween(200, 204);
                em.flush();
                em.clear();
            }
        }

        @ParameterizedTest
        @MethodSource("com.mannschaft.app.webhook.WebhookAuthzContractIT#inexactScopeTypes")
        @DisplayName("作成と一覧: scopeType が TEAM・ORGANIZATION に完全一致しなければ400で、保存済みの内容を返さず、行も増えない")
        void 完全一致しないscopeTypeは400(String stored, String requested) throws Exception {
            Long scopeId = sharedScopeId();
            fixture(stored, scopeId);
            setAuthentication(insertAdmin("TEAM".equals(stored) ? "ORGANIZATION" : "TEAM", scopeId));
            em.flush();
            em.clear();
            String before = snapshot();

            Fixture request = new Fixture(requested, scopeId, 0L, 0L, 0L, 0L);
            for (var operation : operations(request).entrySet()) {
                if (isById(operation.getKey())) {
                    continue;
                }
                var response = mockMvc.perform(operation.getValue()).andReturn().getResponse();
                String body = response.getContentAsString(StandardCharsets.UTF_8);
                assertThat(response.getStatus()).as(operation.getKey() + body).isEqualTo(400);
                assertThat(objectMapper.readTree(body).at("/error/code").asText())
                        .as(operation.getKey()).isEqualTo("COMMON_001");
                assertThat(body).as(operation.getKey()).doesNotContain("宛先", "203.0.113.10", "受信", "鍵");
            }
            em.flush();
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/api/webhooks/endpoints", "/api/webhooks/incoming", "/api/api-keys"})
        @DisplayName("作成: scopeId が無ければ、権限の確認より前に400で、行も増えない")
        void 作成のscopeIdは必須(String path) throws Exception {
            Map<String, Object> body = switch (path) {
                case "/api/webhooks/endpoints" -> createEndpointBody(null);
                case "/api/webhooks/incoming" -> createTokenBody(null);
                default -> issueApiKeyBody(null);
            };
            String before = snapshot();
            setAuthentication(adminAId);
            mockMvc.perform(json(post(path), body)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"));
            em.flush();
            assertThat(snapshot()).isEqualTo(before);
        }

        @Test
        @DisplayName("Service を直接呼んでも、scopeType が null なら COMMON_001")
        void Serviceの一覧もnullを拒否する() {
            for (ThrowingCallable call : List.<ThrowingCallable>of(
                    () -> endpointService.listEndpoints(adminAId, null, teamAId),
                    () -> incomingWebhookService.listTokens(adminAId, null, teamAId),
                    () -> apiKeyService.listApiKeys(adminAId, null, teamAId))) {
                assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_001));
            }
        }

        @ParameterizedTest
        @CsvSource({"TEAM, team", "ORGANIZATION, organization", "TEAM, UNKNOWN"})
        @DisplayName("保存済みの scopeType が完全一致しない行: ID を指定する操作は誰にも403で、何も変わらず、一覧にも出ない")
        void 保存済みの完全一致しない行は扱わない(String original, String stored) throws Exception {
            Long scopeId = sharedScopeId();
            Fixture fixture = fixture(original, scopeId);
            for (String table : List.of("webhook_endpoints", "incoming_webhook_tokens", "api_keys")) {
                em.createNativeQuery("UPDATE " + table + " SET scope_type = :type WHERE scope_id = :id")
                        .setParameter("type", stored).setParameter("id", scopeId).executeUpdate();
            }
            Map<String, Long> admins = Map.of("TEAM", insertAdmin("TEAM", scopeId),
                    "ORGANIZATION", insertAdmin("ORGANIZATION", scopeId));
            em.flush();
            em.clear();
            String before = snapshot();

            for (var admin : admins.entrySet()) {
                setAuthentication(admin.getValue());
                for (var operation : operations(fixture).entrySet()) {
                    if (isById(operation.getKey())) {
                        assertThat(mockMvc.perform(operation.getValue()).andReturn().getResponse().getStatus())
                                .as(admin.getKey() + " " + operation.getKey()).isEqualTo(403);
                    }
                }
                Fixture own = new Fixture(admin.getKey(), scopeId, 0L, 0L, 0L, 0L);
                for (String path : List.of("/api/webhooks/endpoints", "/api/webhooks/incoming", "/api/api-keys")) {
                    mockMvc.perform(list(path, own)).andExpect(status().isOk())
                            .andExpect(jsonPath("$.data").isEmpty());
                }
            }
            em.flush();
            assertThat(snapshot()).isEqualTo(before);

            em.createNativeQuery("UPDATE webhook_endpoints SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", fixture.endpointId()).executeUpdate();
            for (Long admin : admins.values()) {
                setAuthentication(admin);
                mockMvc.perform(post("/api/webhooks/deliveries/{id}/retry", fixture.deliveryLogId()))
                        .andExpect(status().isNotFound());
            }
        }

        private boolean isById(String operation) {
            return !operation.endsWith("作成") && !operation.endsWith("発行") && !operation.endsWith("一覧");
        }

        private Long insertAdmin(String scopeType, Long scopeId) {
            Long userId = insertUser("w2webhook-admin-" + UUID.randomUUID() + "@example.com");
            insertScopeRole(userId, "ADMIN", scopeType, scopeId);
            return userId;
        }

        /** 同じ数値の ID を持つチームと組織を作る。採番の遅い方を、もう一方の ID に合わせる。 */
        private Long sharedScopeId() {
            String slug = "w2-" + UUID.randomUUID().toString().substring(0, 12);
            Long team = TeamOrgFixtureHelper.insertTeam(em, "W2Webhook 同番チーム", slug);
            Long organization = TeamOrgFixtureHelper.insertOrganization(em, "W2Webhook 同番組織", slug);
            Long id = Math.max(team, organization);
            em.createNativeQuery("UPDATE teams SET id = :id WHERE id = :old")
                    .setParameter("id", id).setParameter("old", team).executeUpdate();
            em.createNativeQuery("UPDATE organizations SET id = :id WHERE id = :old")
                    .setParameter("id", id).setParameter("old", organization).executeUpdate();
            return id;
        }

        private record Fixture(String scopeType, Long scopeId, Long endpointId, Long deliveryLogId, Long tokenId,
                               Long apiKeyId) {
        }

        private Fixture fixture(String scopeType) {
            return fixture(scopeType, "TEAM".equals(scopeType) ? teamAId : TeamOrgFixtureHelper.insertOrganization(em,
                    "W2Webhook 組織", "w2-" + UUID.randomUUID().toString().substring(0, 12)));
        }

        private Fixture fixture(String scopeType, Long scopeId) {
            FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_WEBHOOK_SYNC_ENABLED");
            em.createNativeQuery("INSERT INTO webhook_endpoints (scope_type, scope_id, name, url, signing_secret, "
                            + "is_active, timeout_ms, consecutive_failure_count, delivery_format, created_by, version, "
                            + "created_at, updated_at) VALUES (:type, :id, '宛先', 'https://203.0.113.10/hook', "
                            + "'secret', 1, 1000, 0, 'GENERIC', 1, 0, NOW(), NOW())")
                    .setParameter("type", scopeType).setParameter("id", scopeId).executeUpdate();
            Long endpointId = lastId("webhook_endpoints", "scope_id", scopeId);
            em.createNativeQuery("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, "
                            + "request_payload, delivery_status, retry_count, created_at, updated_at) "
                            + "VALUES (:eid, 'x', UUID(), '{}', 'FAILED', 3, NOW(), NOW())")
                    .setParameter("eid", endpointId).executeUpdate();
            em.createNativeQuery("INSERT INTO incoming_webhook_tokens (scope_type, scope_id, name, token, is_active, "
                            + "created_by, version, created_at, updated_at) "
                            + "VALUES (:type, :id, '受信', UUID(), 1, 1, 0, NOW(), NOW())")
                    .setParameter("type", scopeType).setParameter("id", scopeId).executeUpdate();
            em.createNativeQuery("INSERT INTO api_keys (scope_type, scope_id, name, key_prefix, key_hash, "
                            + "scope_permission, rate_limit_per_hour, is_active, created_by, version, created_at, updated_at) "
                            + "VALUES (:type, :id, '鍵', 'mft_test', UUID(), 'READ_ONLY', 1000, 1, 1, 0, NOW(), NOW())")
                    .setParameter("type", scopeType).setParameter("id", scopeId).executeUpdate();
            return new Fixture(scopeType, scopeId, endpointId, lastId("webhook_delivery_logs", "endpoint_id", endpointId),
                    lastId("incoming_webhook_tokens", "scope_id", scopeId), lastId("api_keys", "scope_id", scopeId));
        }

        /** 4つの管理 API の全操作。ADMIN が上から順に実行できる並び（削除は最後）。 */
        private Map<String, MockHttpServletRequestBuilder> operations(Fixture f) throws Exception {
            String endpoints = "/api/webhooks/endpoints";
            Map<String, MockHttpServletRequestBuilder> operations = new LinkedHashMap<>();
            operations.put("宛先の作成", json(post(endpoints), in(f, createEndpointBody(f.scopeId()))));
            operations.put("宛先の一覧", list(endpoints, f));
            operations.put("宛先の取得", get(endpoints + "/{id}", f.endpointId()));
            operations.put("宛先の更新", json(put(endpoints + "/{id}", f.endpointId()), Map.of("name", "改名")));
            operations.put("テスト送信", post(endpoints + "/{id}/test", f.endpointId()));
            operations.put("配信ログ", get(endpoints + "/{id}/deliveries", f.endpointId()));
            operations.put("手動再送", post("/api/webhooks/deliveries/{id}/retry", f.deliveryLogId()));
            operations.put("宛先の削除", delete(endpoints + "/{id}", f.endpointId()));
            operations.put("受信トークンの発行", json(post("/api/webhooks/incoming"), in(f, createTokenBody(f.scopeId()))));
            operations.put("受信トークンの一覧", list("/api/webhooks/incoming", f));
            operations.put("受信トークンの失効", delete("/api/webhooks/incoming/{id}", f.tokenId()));
            operations.put("API キーの発行", json(post("/api/api-keys"), in(f, issueApiKeyBody(f.scopeId()))));
            operations.put("API キーの一覧", list("/api/api-keys", f));
            operations.put("API キーの失効", delete("/api/api-keys/{id}", f.apiKeyId()));
            return operations;
        }

        private Map<String, Object> in(Fixture f, Map<String, Object> body) {
            body.put("scopeType", f.scopeType());
            return body;
        }

        private MockHttpServletRequestBuilder list(String path, Fixture f) {
            MockHttpServletRequestBuilder request = get(path).param("scopeId", f.scopeId().toString());
            return f.scopeType() == null ? request : request.param("scopeType", f.scopeType());
        }

        /** 4つの表の中身。拒否された操作が何も変えていないことの確認に使う。 */
        private String snapshot() {
            StringBuilder rows = new StringBuilder();
            for (String table : TABLES) {
                for (Object row : em.createNativeQuery("SELECT * FROM " + table + " ORDER BY id").getResultList()) {
                    rows.append(table).append(Arrays.toString((Object[]) row)).append('\n');
                }
            }
            return rows.toString();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 複数の Nested で使うヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 保存済みの行の scopeType と、リクエストで渡す完全一致しない値の組。 */
    static Stream<Arguments> inexactScopeTypes() {
        return Stream.of("TEAM", "ORGANIZATION").flatMap(stored -> Stream.of(
                        stored.toLowerCase(Locale.ROOT), stored.charAt(0) + stored.substring(1).toLowerCase(Locale.ROOT),
                        stored + " ", " " + stored, "", "UNKNOWN", null)
                .map(requested -> Arguments.of(stored, requested)));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private Long insertSystemAdmin() {
        RoleSeedSupport.ensureCanonical(em, "SYSTEM_ADMIN");
        Long userId = insertUser("w2webhook-sysadmin-" + UUID.randomUUID() + "@example.com");
        MembershipTestHelper.insertUserRole(em, userId, "SYSTEM_ADMIN", null, null);
        return userId;
    }

    /** MANAGE_INTEGRATION まで付けた DEPUTY_ADMIN。権限を持っていても通らないことを確かめる。 */
    private Long insertDeputy(String scopeType, Long scopeId) {
        Long userId = insertUser("w2webhook-deputy-" + UUID.randomUUID() + "@example.com");
        insertScopeRole(userId, "DEPUTY_ADMIN", scopeType, scopeId);
        if ("TEAM".equals(scopeType)) {
            MembershipTestHelper.grantTeamDeputyPermission(em, userId, scopeId, "MANAGE_INTEGRATION");
        } else {
            em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                    + "SELECT 'MANAGE_INTEGRATION', '外部連携の管理', 'ORGANIZATION', NOW(), NOW() FROM DUAL WHERE NOT "
                    + "EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_INTEGRATION')").executeUpdate();
            MembershipTestHelper.grantOrganizationDeputyPermission(em, userId, scopeId, "MANAGE_INTEGRATION");
        }
        return userId;
    }

    private void insertScopeRole(Long userId, String role, String scopeType, Long scopeId) {
        RoleSeedSupport.ensureCanonical(em, role);
        boolean team = "TEAM".equals(scopeType);
        MembershipTestHelper.insertUserRole(em, userId, role, team ? scopeId : null, team ? null : scopeId);
    }

    private Long lastId(String table, String column, Long value) {
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM " + table + " WHERE " + column + " = :v")
                .setParameter("v", value).getSingleResult()).longValue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエストボディヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> issueApiKeyBody(Long scopeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", scopeId);
        body.put("name", "W2Webhook APIキー");
        body.put("description", "契約テスト用");
        body.put("scopePermission", "READ_ONLY");
        return body;
    }

    private Map<String, Object> createTokenBody(Long scopeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", scopeId);
        body.put("name", "W2Webhook 受信トークン");
        body.put("description", "契約テスト用");
        return body;
    }

    private Map<String, Object> createEndpointBody(Long scopeId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", scopeId);
        body.put("name", "W2Webhook エンドポイント");
        // 文書用アドレス（RFC 5737）。外部 DNS の有無で結果が変わらないようにする
        body.put("url", "https://203.0.113.10/w2webhook/receive");
        body.put("description", "契約テスト用");
        body.put("timeoutMs", 2000);
        body.put("eventTypes", List.of());
        return body;
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void insertRole(String name, String displayName, int priority) {
        boolean exists = ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue() > 0;
        if (exists) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "VALUES (:name, :dn, :priority, 0, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("dn", displayName)
                .setParameter("priority", priority)
                .executeUpdate();
    }

    private Long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'W2Webhook', 'テスト', 'W2Webhook テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private void insertUserRole(Long uid, Long roleIdParam, Long teamIdParam) {
        em.createNativeQuery(
                        "INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                                + "VALUES (:uid, :rid, :tid, NULL, NOW(), NOW())")
                .setParameter("uid", uid)
                .setParameter("rid", roleIdParam)
                .setParameter("tid", teamIdParam)
                .executeUpdate();
    }

    /** チームの非ADMIN一般メンバー(MEMBER)としてmembershipsに登録する。 */
    private void insertMembership(Long uid, Long teamIdParam) {
        em.createNativeQuery(
                        "INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, "
                                + "created_at, updated_at) "
                                + "VALUES (:uid, 'TEAM', :tid, 'MEMBER', NOW(), NOW(), NOW())")
                .setParameter("uid", uid)
                .setParameter("tid", teamIdParam)
                .executeUpdate();
    }
}
