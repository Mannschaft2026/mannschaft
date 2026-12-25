package com.mannschaft.app.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.webhook.service.ApiKeyService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Webhook 画面（チーム・組織の /webhooks）が読む応答と、画面から行う更新の契約テスト。
 *
 * <p>認可は {@link WebhookAuthzContractIT} が検査する。ここでは正当な ADMIN の操作で、画面に必要な項目が
 * DB から読み直しても返ること、送信 Webhook の編集・作成が 500 にならないことを実 MySQL で検査する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("Webhook 画面の API 契約テスト")
class WebhookScreenContractIT extends AbstractMySqlIntegrationTest {

    /** 保存時に宛先の名前解決が走るため、外部 DNS に依存しない文書用の IP（RFC 5737）を使う。 */
    private static final String RESOLVABLE_URL = "https://203.0.113.10/webhook";
    /** 決して解決されない予約ドメイン（RFC 2606）。 */
    private static final String UNRESOLVABLE_URL = "https://webhook-receiver.invalid/webhook";
    private static final String ADMIN_EMAIL = "webhook-screen-admin@example.com";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ApiKeyService apiKeyService;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;

    @BeforeEach
    void setUp() {
        em.createNativeQuery("INSERT IGNORE INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                + "VALUES ('ADMIN', '管理者', 2, 0, NOW(), NOW())").executeUpdate();
        Long roleId = id("SELECT id FROM roles WHERE name = 'ADMIN'");
        var email = MembershipTestHelper.userEmailColumns(em, ADMIN_EMAIL);
        em.createNativeQuery("INSERT INTO users ("
                        + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, '画面', '試験', '画面試験', 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", email.ciphertext()).setParameter("lookup", email.lookup()).executeUpdate();
        Long userId = MembershipTestHelper.findUserIdByEmail(em, ADMIN_EMAIL);
        em.createNativeQuery("INSERT INTO teams "
                + "(name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at) "
                + "VALUES ('Webhook 画面試験チーム', 'PUBLIC', 1, 0, 0, "
                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        teamId = id("SELECT id FROM teams WHERE name = 'Webhook 画面試験チーム'");
        em.createNativeQuery("INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                        + "VALUES (:uid, :rid, :tid, NULL, NOW(), NOW())")
                .setParameter("uid", userId).setParameter("rid", roleId).setParameter("tid", teamId).executeUpdate();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("APIキー一覧: 発行時に選んだ権限・有効状態・最終使用日時が、DB から読み直しても返る")
    void APIキー一覧は権限と状態と最終使用を返す() throws Exception {
        String rawKey = data(send(post("/api/api-keys"), scoped(Map.of(
                "name", "連携キー", "permissions", List.of("read:members", "write:posts"))))
                .andExpect(status().isCreated())).path("rawKey").asText();
        reread();

        listApiKeys()
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].permissions", contains("read:members", "write:posts")))
                .andExpect(jsonPath("$.data[0].isActive").value(true))
                .andExpect(jsonPath("$.data[0].lastUsedAt").value(nullValue()))
                .andExpect(jsonPath("$.data[0].rawKey").doesNotExist());

        apiKeyService.verifyApiKey(rawKey);
        reread();
        listApiKeys().andExpect(jsonPath("$.data[0].lastUsedAt").isNotEmpty());

        em.createNativeQuery("UPDATE api_keys SET is_active = 0 WHERE scope_id = :tid")
                .setParameter("tid", teamId).executeUpdate();
        em.clear();
        listApiKeys().andExpect(jsonPath("$.data[0].isActive").value(false));
    }

    @Test
    @DisplayName("APIキー一覧: 権限を記録していなかった頃のキー（NULL）は空の配列で返る")
    void 権限の記録が無いAPIキーは空配列を返す() throws Exception {
        send(post("/api/api-keys"), scoped(Map.of("name", "旧キー", "permissions", List.of("read:members"))))
                .andExpect(status().isCreated());
        em.flush();
        em.createNativeQuery("UPDATE api_keys SET permissions = NULL WHERE scope_id = :tid")
                .setParameter("tid", teamId).executeUpdate();
        em.clear();

        listApiKeys().andExpect(jsonPath("$.data[0].permissions", empty()));
    }

    @Test
    @DisplayName("送信Webhookの編集: 購読中のイベントを残したまま、外す・足すが同時にできる")
    void 購読中のイベントを残したまま編集できる() throws Exception {
        long endpointId = createEndpoint(List.of("team.member.joined", "team.member.left"));
        Long keptId = subscriptionId(endpointId, "team.member.joined");

        send(put("/api/webhooks/endpoints/{id}", endpointId), Map.of(
                "name", "改称", "eventTypes",
                List.of("team.member.joined", "team.post.published", "team.post.published")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes",
                        containsInAnyOrder("team.member.joined", "team.post.published")));
        reread();

        mockMvc.perform(get("/api/webhooks/endpoints/{id}", endpointId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("改称"))
                .andExpect(jsonPath("$.data.eventTypes",
                        containsInAnyOrder("team.member.joined", "team.post.published")));
        assertThat(subscriptionId(endpointId, "team.member.joined")).as("残した購読は作り直さない").isEqualTo(keptId);
    }

    @Test
    @DisplayName("送信Webhookの編集: イベントを空にすると購読が無くなり、省略すると変わらない")
    void イベントの空と省略を区別する() throws Exception {
        long endpointId = createEndpoint(List.of("team.member.joined"));

        send(put("/api/webhooks/endpoints/{id}", endpointId), Map.of("name", "改称"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes", contains("team.member.joined")));
        send(put("/api/webhooks/endpoints/{id}", endpointId), Map.of("eventTypes", List.of()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes", empty()));
    }

    @Test
    @DisplayName("送信Webhook: 宛先のホスト名を解決できないと、作成も編集も 400（WEBHOOK_015）で何も保存しない")
    void 解決できない宛先は400() throws Exception {
        send(post("/api/webhooks/endpoints"), endpointBody(UNRESOLVABLE_URL, List.of()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_015"));
        assertThat(id("SELECT COUNT(*) FROM webhook_endpoints WHERE scope_id = " + teamId)).isZero();

        long endpointId = createEndpoint(List.of());
        send(put("/api/webhooks/endpoints/{id}", endpointId), Map.of("url", UNRESOLVABLE_URL))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_015"));
        reread();
        mockMvc.perform(get("/api/webhooks/endpoints/{id}", endpointId))
                .andExpect(jsonPath("$.data.url").value(RESOLVABLE_URL));
    }

    @Test
    @DisplayName("配信ログ: 画面が読む項目名（eventType・status・statusCode・sentAt）で返る")
    void 配信ログの項目名() throws Exception {
        long endpointId = createEndpoint(List.of());
        em.createNativeQuery("INSERT INTO webhook_delivery_logs "
                        + "(endpoint_id, event_type, event_id, request_payload, response_status, delivery_status, "
                        + "retry_count, created_at, updated_at) "
                        + "VALUES (:eid, 'team.member.joined', UUID(), '{}', 200, 'SUCCESS', 0, NOW(), NOW())")
                .setParameter("eid", endpointId).executeUpdate();

        mockMvc.perform(get("/api/webhooks/endpoints/{id}/deliveries", endpointId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].eventType").value("team.member.joined"))
                .andExpect(jsonPath("$.data[0].status").value("SUCCESS"))
                .andExpect(jsonPath("$.data[0].statusCode").value(200))
                .andExpect(jsonPath("$.data[0].sentAt").isNotEmpty());
    }

    // ── ヘルパー ──

    private ResultActions listApiKeys() throws Exception {
        return mockMvc.perform(get("/api/api-keys").param("scopeType", "TEAM").param("scopeId", teamId.toString()))
                .andExpect(status().isOk());
    }

    private long createEndpoint(List<String> eventTypes) throws Exception {
        long endpointId = data(send(post("/api/webhooks/endpoints"), endpointBody(RESOLVABLE_URL, eventTypes))
                .andExpect(status().isCreated())).path("id").asLong();
        reread();
        return endpointId;
    }

    private Map<String, Object> endpointBody(String url, List<String> eventTypes) {
        return scoped(Map.of("name", "通知先", "url", url, "eventTypes", eventTypes));
    }

    private Map<String, Object> scoped(Map<String, Object> fields) {
        Map<String, Object> body = new LinkedHashMap<>(fields);
        body.put("scopeType", "TEAM");
        body.put("scopeId", teamId);
        return body;
    }

    private ResultActions send(
            MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions actions) throws Exception {
        return objectMapper.readTree(actions.andReturn().getResponse().getContentAsString()).path("data");
    }

    /** 永続化コンテキストを捨て、以降の読み取りを DB から行わせる。 */
    private void reread() {
        em.flush();
        em.clear();
    }

    private Long subscriptionId(long endpointId, String eventType) {
        return id("SELECT id FROM webhook_event_subscriptions WHERE endpoint_id = " + endpointId
                + " AND event_type = '" + eventType + "'");
    }

    private Long id(String sql) {
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
    }
}
