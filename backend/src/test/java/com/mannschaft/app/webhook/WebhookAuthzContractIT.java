package com.mannschaft.app.webhook;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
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
 * 出陣前は全入口に認可（{@code AccessControlService.checkAdminOrAbove}）が存在せず、
 * 誰でも他スコープの APIキー・Webhookシークレット・受信トークンを閲覧/操作できた（IDOR）。</p>
 *
 * <p>金型: {@code TeamAdvertiserScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} +
 * 実MySQL + 手動 SecurityContext）。Spring Security フィルタは無効化するが、越境403は
 * {@code AccessControlService.checkAdminOrAbove} のアプリケーション層例外（{@code COMMON_002} → 403）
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
        @DisplayName("未認証は401、一般メンバー・他チームの ADMIN・SYSTEM_ADMIN は403で、状態は変わらない")
        void 管理者以外は拒否される() throws Exception {
            SecurityContextHolder.clearContext();
            assertAllRejected(HttpStatus.UNAUTHORIZED);
            for (Long userId : List.of(memberAId, adminBId, insertSystemAdmin())) {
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
        @DisplayName("削除済みの宛先の再送は、管理者以外にはこれまでどおり404で、存在を知らせない")
        void 削除済みの宛先は管理者以外に404() throws Exception {
            em.createNativeQuery("UPDATE webhook_endpoints SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", endpointId).executeUpdate();
            for (Long userId : List.of(memberAId, adminBId, insertSystemAdmin())) {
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

        private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body)
                throws Exception {
            return request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }

        private Long insertSystemAdmin() {
            RoleSeedSupport.ensureCanonical(em, "SYSTEM_ADMIN");
            Long userId = insertUser("w2webhook-sysadmin-" + java.util.UUID.randomUUID() + "@example.com");
            MembershipTestHelper.insertUserRole(em, userId, "SYSTEM_ADMIN", null, null);
            return userId;
        }

        private Long lastId(String table, String column, Long value) {
            return ((Number) em.createNativeQuery("SELECT MAX(id) FROM " + table + " WHERE " + column + " = :v")
                    .setParameter("v", value).getSingleResult()).longValue();
        }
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
