package com.mannschaft.app.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.webhook.service.ApiKeyService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F09.9 Webhook / APIキーの入出力契約テスト（実MySQL）。
 *
 * <p>認可は {@link WebhookAuthzContractIT} が担う。本クラスは項目名・保存・購読の差分更新・
 * 一覧の集計を固定する。一意制約違反を取りこぼさないよう、更新後は必ず flush して
 * DB の行をネイティブ SQL で確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F09.9 Webhook / APIキー 入出力契約テスト")
class WebhookContractIT extends AbstractMySqlIntegrationTest {

    /** 文書用アドレス（RFC 5737）。名前解決も外部通信も起こさない。 */
    private static final String VALID_URL = "https://203.0.113.10/hook";

    /** 必ず解決できない TLD（RFC 2606）。 */
    private static final String UNRESOLVABLE_URL = "https://webhook-contract.invalid/hook";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private CacheManager cacheManager;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;

    @BeforeEach
    void setUp() {
        insertRole("ADMIN", "管理者", 2);
        Long adminId = insertUser("webhook-contract-admin@example.com");
        teamId = insertTeam("WebhookContract チーム");
        insertUserRole(adminId, roleId("ADMIN"), teamId);
        // 一覧は FEATURE_WEBHOOK_SYNC_ENABLED で開閉される。テスト用 DB にはフラグの seed が無い
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_WEBHOOK_SYNC_ENABLED");
        flushAndClear();
        setAuthentication(adminId);
    }

    /** フラグの行はロールバックで消えるが、キャッシュは残るため他のテストへ持ち越さない。 */
    @AfterEach
    void clearFlagCaches() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // APIキー
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("READ_ONLY で発行したキーは、発行応答・DB・一覧・検証結果のすべてで READ_ONLY になる")
    void 発行したscopePermissionが保存され一覧と検証に反映される() throws Exception {
        JsonNode issued = data(issueApiKey("READ_ONLY")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.scopePermission").value("READ_ONLY"))
                .andExpect(jsonPath("$.data.isActive").value(true))
                .andExpect(jsonPath("$.data", hasKey("lastUsedAt")))
                .andExpect(jsonPath("$.data.lastUsedAt").value(nullValue()))
                .andExpect(jsonPath("$.data.rawKey").isNotEmpty())
                .andExpect(jsonPath("$.data", not(hasKey("permissions"))))
                .andExpect(jsonPath("$.data", not(hasKey("active")))));
        flushAndClear();

        assertThat(em.createNativeQuery("SELECT scope_permission FROM api_keys WHERE id = :id")
                .setParameter("id", issued.path("id").asLong())
                .getSingleResult()).isEqualTo("READ_ONLY");

        listApiKeys()
                .andExpect(jsonPath("$.data[0].scopePermission").value("READ_ONLY"))
                .andExpect(jsonPath("$.data[0].isActive").value(true))
                .andExpect(jsonPath("$.data[0]", hasKey("lastUsedAt")))
                .andExpect(jsonPath("$.data[0].lastUsedAt").value(nullValue()))
                .andExpect(jsonPath("$.data[0]", not(hasKey("rawKey"))))
                .andExpect(jsonPath("$.data[0]", not(hasKey("permissions"))))
                .andExpect(jsonPath("$.data[0]", not(hasKey("active"))));

        assertThat(apiKeyService.verifyApiKey(issued.path("rawKey").asText()).scopePermission())
                .isEqualTo(ApiKeyScopePermission.READ_ONLY);
        flushAndClear();

        listApiKeys().andExpect(jsonPath("$.data[0].lastUsedAt").isNotEmpty());
    }

    @Test
    @DisplayName("READ_WRITE で発行したキーは READ_WRITE のまま検証される")
    void READ_WRITEで発行できる() throws Exception {
        JsonNode issued = data(issueApiKey("READ_WRITE")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.scopePermission").value("READ_WRITE")));
        flushAndClear();

        assertThat(apiKeyService.verifyApiKey(issued.path("rawKey").asText()).scopePermission())
                .isEqualTo(ApiKeyScopePermission.READ_WRITE);
    }

    @Test
    @DisplayName("無効化されたキーは一覧で isActive=false になる")
    void 無効なキーはisActiveがfalse() throws Exception {
        long id = data(issueApiKey("READ_ONLY").andExpect(status().isCreated())).path("id").asLong();
        em.flush();
        em.createNativeQuery("UPDATE api_keys SET is_active = 0 WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        em.clear();

        listApiKeys().andExpect(jsonPath("$.data[0].isActive").value(false));
    }

    @Test
    @DisplayName("scopePermission の欠落・null・不正値は400で、キーは作られない")
    void scopePermissionの欠落と不正値は400() throws Exception {
        Map<String, Object> missing = apiKeyBody("READ_ONLY");
        missing.remove("scopePermission");
        postJson("/api/api-keys", missing).andExpect(status().isBadRequest());
        issueApiKey(null).andExpect(status().isBadRequest());
        issueApiKey("ADMIN").andExpect(status().isBadRequest());

        assertThat(count("SELECT COUNT(*) FROM api_keys WHERE scope_id = :id", teamId)).isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 宛先のホスト名解決
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("作成: ホスト名を解決できない宛先は400 WEBHOOK_015")
    void 作成でホスト名を解決できなければWEBHOOK_015() throws Exception {
        Map<String, Object> body = endpointBody("解決不能", List.of());
        body.put("url", UNRESOLVABLE_URL);

        postJson("/api/webhooks/endpoints", body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_015"));
    }

    @Test
    @DisplayName("更新: ホスト名を解決できない宛先は400 WEBHOOK_015 で、宛先は変わらない")
    void 更新でホスト名を解決できなければWEBHOOK_015() throws Exception {
        long id = createEndpoint("更新対象", List.of());

        updateEndpoint(id, Map.of("url", UNRESOLVABLE_URL))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_015"));
        flushAndClear();

        assertThat(em.createNativeQuery("SELECT url FROM webhook_endpoints WHERE id = :id")
                .setParameter("id", id).getSingleResult()).isEqualTo(VALID_URL);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 購読の差分更新
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("購読更新: 残すイベントの行は同じまま、外したものを消し、新しいものを足す")
    void 購読は差分だけ更新される() throws Exception {
        long id = createEndpoint("差分", List.of("INCIDENT_CREATED", "SCHEDULE_CREATED"));
        Map<String, Long> before = subscriptionIds(id);

        updateEndpoint(id, Map.of("eventTypes", List.of("SCHEDULE_CREATED", "MEMBER_JOINED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes",
                        containsInAnyOrder("SCHEDULE_CREATED", "MEMBER_JOINED")));
        flushAndClear();

        Map<String, Long> after = subscriptionIds(id);
        assertThat(after).containsOnlyKeys("SCHEDULE_CREATED", "MEMBER_JOINED")
                .containsEntry("SCHEDULE_CREATED", before.get("SCHEDULE_CREATED"));
    }

    @Test
    @DisplayName("購読更新: 同じ一覧をそのまま送り直しても成功し、行は変わらない")
    void 同じ購読を送り直しても成功する() throws Exception {
        long id = createEndpoint("同一", List.of("INCIDENT_CREATED", "SCHEDULE_CREATED"));
        Map<String, Long> before = subscriptionIds(id);

        updateEndpoint(id, Map.of("eventTypes", List.of("INCIDENT_CREATED", "SCHEDULE_CREATED")))
                .andExpect(status().isOk());
        flushAndClear();

        assertThat(subscriptionIds(id)).isEqualTo(before);
    }

    @Test
    @DisplayName("購読更新: 入力の重複は1件にまとめる")
    void 入力の重複は1件になる() throws Exception {
        long id = createEndpoint("重複", List.of("INCIDENT_CREATED"));

        updateEndpoint(id, Map.of("eventTypes",
                List.of("INCIDENT_CREATED", "INCIDENT_CREATED", "MEMBER_JOINED", "MEMBER_JOINED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes",
                        containsInAnyOrder("INCIDENT_CREATED", "MEMBER_JOINED")));
        flushAndClear();

        assertThat(subscriptionIds(id)).containsOnlyKeys("INCIDENT_CREATED", "MEMBER_JOINED");
    }

    @Test
    @DisplayName("購読更新: 空配列は全解除、eventTypes なし（null）は変更なし")
    void 空配列は全解除でnullは変更なし() throws Exception {
        long id = createEndpoint("解除", List.of("INCIDENT_CREATED"));
        Map<String, Long> before = subscriptionIds(id);

        updateEndpoint(id, Map.of("name", "名前だけ変更"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes", containsInAnyOrder("INCIDENT_CREATED")));
        flushAndClear();
        assertThat(subscriptionIds(id)).isEqualTo(before);

        updateEndpoint(id, Map.of("eventTypes", List.of()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes").isEmpty());
        flushAndClear();
        assertThat(subscriptionIds(id)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 最終配信日時・連続失敗回数
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("一覧・取得・更新の応答に、最新の配信日時と連続失敗回数が載る")
    void 最終配信日時と連続失敗回数が載る() throws Exception {
        long delivered = createEndpoint("配信済み", List.of("INCIDENT_CREATED", "MEMBER_JOINED"));
        long untouched = createEndpoint("未配信", List.of("SCHEDULE_CREATED"));
        insertDeliveryLog(delivered, "2026-01-03 10:20:30");
        insertDeliveryLog(delivered, "2026-01-01 00:00:00");
        em.createNativeQuery("UPDATE webhook_endpoints SET consecutive_failure_count = 3 WHERE id = :id")
                .setParameter("id", delivered).executeUpdate();
        em.clear();

        JsonNode list = data(listEndpoints());
        assertThat(list).hasSize(2);
        for (JsonNode e : list) {
            boolean isDelivered = e.path("id").asLong() == delivered;
            assertThat(e.path("failureCount").isInt()).isTrue();
            assertThat(e.path("failureCount").asInt()).isEqualTo(isDelivered ? 3 : 0);
            assertThat(e.has("lastDeliveredAt")).isTrue();
            if (isDelivered) {
                assertThat(e.path("lastDeliveredAt").asText()).startsWith("2026-01-03T10:20:30");
                assertThat(e.path("eventTypes")).extracting(JsonNode::asText)
                        .containsExactlyInAnyOrder("INCIDENT_CREATED", "MEMBER_JOINED");
            } else {
                assertThat(e.path("id").asLong()).isEqualTo(untouched);
                assertThat(e.path("lastDeliveredAt").isNull()).isTrue();
                assertThat(e.path("eventTypes")).extracting(JsonNode::asText)
                        .containsExactly("SCHEDULE_CREATED");
            }
        }

        JsonNode single = data(mockMvc.perform(get("/api/webhooks/endpoints/{id}", delivered))
                .andExpect(status().isOk()));
        JsonNode updated = data(updateEndpoint(delivered, Map.of("name", "改名"))
                .andExpect(status().isOk()));
        for (JsonNode e : List.of(single, updated)) {
            assertThat(e.path("lastDeliveredAt").asText()).startsWith("2026-01-03T10:20:30");
            assertThat(e.path("failureCount").asInt()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("配信ログの応答は、画面が読む項目名で種別・応答コード・状態・送信日時を返す")
    void 配信ログの項目名が画面と合う() throws Exception {
        long endpointId = createEndpoint("配信ログ", List.of("INCIDENT_CREATED"));
        insertDeliveryLog(endpointId, "2026-01-01 00:00:00");
        insertDeliveryLog(endpointId, "2026-01-03 10:20:30");
        em.createNativeQuery("UPDATE webhook_delivery_logs SET delivery_status = 'SUCCESS', response_status = 204 "
                        + "WHERE endpoint_id = :eid AND created_at >= '2026-01-02'")
                .setParameter("eid", endpointId).executeUpdate();
        em.clear();

        JsonNode logs = data(mockMvc.perform(get("/api/webhooks/endpoints/{id}/deliveries", endpointId))
                .andExpect(status().isOk()));

        assertThat(logs).hasSize(2);
        JsonNode succeeded = logs.get(0);
        assertThat(succeeded.path("endpointId").asLong()).isEqualTo(endpointId);
        assertThat(succeeded.path("eventType").asText()).isEqualTo("INCIDENT_CREATED");
        assertThat(succeeded.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(succeeded.path("statusCode").asInt()).isEqualTo(204);
        assertThat(succeeded.path("sentAt").asText()).startsWith("2026-01-03T10:20:30");
        JsonNode failed = logs.get(1);
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.has("statusCode")).isTrue();
        assertThat(failed.path("statusCode").isNull()).isTrue();
    }

    @Test
    @DisplayName("一覧の SQL 本数はエンドポイント数に比例しない")
    void 一覧はN1にならない() throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            createEndpoint("1件目", List.of("INCIDENT_CREATED"));
            data(listEndpoints()); // 機能フラグ等のキャッシュを温める
            long one = listStatementCount(stats, 1);
            createEndpoint("2件目", List.of("SCHEDULE_CREATED"));
            createEndpoint("3件目", List.of("MEMBER_JOINED"));
            long three = listStatementCount(stats, 3);

            assertThat(three).isEqualTo(one);
        } finally {
            stats.setStatisticsEnabled(wasEnabled);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 操作ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private long listStatementCount(Statistics stats, int expectedSize) throws Exception {
        flushAndClear();
        stats.clear();
        assertThat(data(listEndpoints())).hasSize(expectedSize);
        return stats.getPrepareStatementCount();
    }

    private ResultActions issueApiKey(String scopePermission) throws Exception {
        return postJson("/api/api-keys", apiKeyBody(scopePermission));
    }

    private Map<String, Object> apiKeyBody(String scopePermission) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", teamId);
        body.put("name", "契約テスト APIキー");
        body.put("scopePermission", scopePermission);
        return body;
    }

    private ResultActions listApiKeys() throws Exception {
        return mockMvc.perform(get("/api/api-keys")
                        .param("scopeType", "TEAM")
                        .param("scopeId", teamId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    private Map<String, Object> endpointBody(String name, List<String> eventTypes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scopeType", "TEAM");
        body.put("scopeId", teamId);
        body.put("name", name);
        body.put("url", VALID_URL);
        body.put("eventTypes", eventTypes);
        return body;
    }

    private long createEndpoint(String name, List<String> eventTypes) throws Exception {
        long id = data(postJson("/api/webhooks/endpoints", endpointBody(name, eventTypes))
                .andExpect(status().isCreated())).path("id").asLong();
        flushAndClear();
        return id;
    }

    private ResultActions updateEndpoint(long id, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put("/api/webhooks/endpoints/{id}", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions listEndpoints() throws Exception {
        return mockMvc.perform(get("/api/webhooks/endpoints")
                        .param("scopeType", "TEAM")
                        .param("scopeId", teamId.toString()))
                .andExpect(status().isOk());
    }

    private ResultActions postJson(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions actions) throws Exception {
        return objectMapper.readTree(actions.andReturn().getResponse().getContentAsString()).path("data");
    }

    /** DB にある購読行を event_type → id で返す（flush 済みの実データを見る）。 */
    private Map<String, Long> subscriptionIds(long endpointId) {
        Map<String, Long> ids = new LinkedHashMap<>();
        for (Object row : em.createNativeQuery(
                        "SELECT event_type, id FROM webhook_event_subscriptions "
                                + "WHERE endpoint_id = :id ORDER BY id")
                .setParameter("id", endpointId).getResultList()) {
            Object[] cols = (Object[]) row;
            ids.put((String) cols[0], ((Number) cols[1]).longValue());
        }
        return ids;
    }

    private long count(String sql, Long id) {
        return ((Number) em.createNativeQuery(sql).setParameter("id", id).getSingleResult()).longValue();
    }

    private void insertDeliveryLog(long endpointId, String createdAt) {
        em.createNativeQuery(
                        "INSERT INTO webhook_delivery_logs "
                                + "(endpoint_id, event_type, event_id, request_payload, delivery_status, "
                                + "retry_count, created_at, updated_at) "
                                + "VALUES (:eid, 'INCIDENT_CREATED', UUID(), '{}', 'FAILED', 0, :at, :at)")
                .setParameter("eid", endpointId)
                .setParameter("at", createdAt)
                .executeUpdate();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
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
                                + "VALUES (:email, :emailLookup, 'WebhookContract', 'テスト', 'WebhookContract テスト', 'ACTIVE', "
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
}
