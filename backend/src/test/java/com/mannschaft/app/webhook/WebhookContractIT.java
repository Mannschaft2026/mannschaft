package com.mannschaft.app.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
        RoleSeedSupport.ensureCanonical(em, "ADMIN");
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
    // 名前と URL の入力検査（列の長さは webhook_endpoints・incoming_webhook_tokens・api_keys の migration）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @MethodSource("invalidNames")
    @DisplayName("名前が空・空白だけ・100文字超なら400で、送信・受信 Webhook も API キーも作られない")
    void 名前の誤りは作成で400(String name) throws Exception {
        Map<String, Object> incoming = new LinkedHashMap<>(
                Map.of("scopeType", "TEAM", "scopeId", teamId));
        incoming.put("name", name);
        Map<String, Object> apiKey = apiKeyBody("READ_ONLY");
        apiKey.put("name", name);

        assertFieldRejected(postJson("/api/webhooks/endpoints", endpointBody(name, List.of())), "name");
        assertFieldRejected(postJson("/api/webhooks/incoming", incoming), "name");
        assertFieldRejected(postJson("/api/api-keys", apiKey), "name");

        for (String table : List.of("webhook_endpoints", "incoming_webhook_tokens", "api_keys")) {
            assertThat(count("SELECT COUNT(*) FROM " + table + " WHERE scope_id = :id", teamId)).isZero();
        }
    }

    static Stream<String> invalidNames() {
        return Stream.of(null, "", "  ", "\n\t", "\u3000", "あ".repeat(101));
    }

    @ParameterizedTest
    @MethodSource("invalidNames")
    @DisplayName("更新の名前も同じ検査をする。ただし null は変更なし")
    void 名前の誤りは更新で400(String name) throws Exception {
        long id = createEndpoint("元の名前", List.of());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);

        ResultActions updated = updateEndpoint(id, body);
        if (name == null) {
            updated.andExpect(status().isOk());
        } else {
            assertFieldRejected(updated, "name");
        }
        flushAndClear();

        assertThat(em.createNativeQuery("SELECT name FROM webhook_endpoints WHERE id = :id")
                .setParameter("id", id).getSingleResult()).isEqualTo("元の名前");
    }

    @Test
    @DisplayName("名前100文字・URL 1000文字ちょうどは保存でき、URL が1001文字なら作成も更新も400")
    void 名前とURLの長さの境界() throws Exception {
        String name = "あ".repeat(100);
        String url = VALID_URL + "a".repeat(1000 - VALID_URL.length());
        Map<String, Object> body = endpointBody(name, List.of());
        body.put("url", url);

        long id = data(postJson("/api/webhooks/endpoints", body).andExpect(status().isCreated())).path("id").asLong();
        flushAndClear();
        body.put("url", url + "a");
        assertFieldRejected(postJson("/api/webhooks/endpoints", body), "url");
        assertFieldRejected(updateEndpoint(id, Map.of("url", url + "a")), "url");
        flushAndClear();

        assertThat((Object[]) em.createNativeQuery("SELECT name, url FROM webhook_endpoints WHERE id = :id")
                .setParameter("id", id).getSingleResult()).containsExactly(name, url);
    }

    private static void assertFieldRejected(ResultActions actions, String field) throws Exception {
        actions.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                .andExpect(jsonPath("$.error.fieldErrors[0].field").value(field));
    }

    @Test
    @DisplayName("HTTPS でも形式が誤っている URL の文言は、形式の誤りだと分かる")
    void 形式の誤りも文言に含む() throws Exception {
        Map<String, Object> body = endpointBody("形式", List.of());
        body.put("url", "https://my_host.example.com/hook");

        postJson("/api/webhooks/endpoints", body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_002"))
                .andExpect(jsonPath("$.error.message").value("URLの形式が正しくありません。https:// で始まる有効なURLを指定してください"));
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
        long id = createEndpoint("差分", List.of("team.event.created", "team.schedule.updated"));
        Map<String, Long> before = subscriptionIds(id);

        updateEndpoint(id, Map.of("eventTypes", List.of("team.schedule.updated", "team.member.joined")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes",
                        containsInAnyOrder("team.schedule.updated", "team.member.joined")));
        flushAndClear();

        Map<String, Long> after = subscriptionIds(id);
        assertThat(after).containsOnlyKeys("team.schedule.updated", "team.member.joined")
                .containsEntry("team.schedule.updated", before.get("team.schedule.updated"));
    }

    @Test
    @DisplayName("購読更新: 同じ一覧をそのまま送り直しても成功し、行は変わらない")
    void 同じ購読を送り直しても成功する() throws Exception {
        long id = createEndpoint("同一", List.of("team.event.created", "team.schedule.updated"));
        Map<String, Long> before = subscriptionIds(id);

        updateEndpoint(id, Map.of("eventTypes", List.of("team.event.created", "team.schedule.updated")))
                .andExpect(status().isOk());
        flushAndClear();

        assertThat(subscriptionIds(id)).isEqualTo(before);
    }

    @Test
    @DisplayName("購読更新: 入力の重複は1件にまとめる")
    void 入力の重複は1件になる() throws Exception {
        long id = createEndpoint("重複", List.of("team.event.created"));

        updateEndpoint(id, Map.of("eventTypes",
                List.of("team.event.created", "team.event.created", "team.member.joined", "team.member.joined")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes",
                        containsInAnyOrder("team.event.created", "team.member.joined")));
        flushAndClear();

        assertThat(subscriptionIds(id)).containsOnlyKeys("team.event.created", "team.member.joined");
    }

    @Test
    @DisplayName("購読更新: 空配列は全解除、eventTypes なし（null）は変更なし")
    void 空配列は全解除でnullは変更なし() throws Exception {
        long id = createEndpoint("解除", List.of("team.event.created"));
        Map<String, Long> before = subscriptionIds(id);

        updateEndpoint(id, Map.of("name", "名前だけ変更"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes", containsInAnyOrder("team.event.created")));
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
        long delivered = createEndpoint("配信済み", List.of("team.event.created", "team.member.joined"));
        long untouched = createEndpoint("未配信", List.of("team.schedule.updated"));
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
                assertThat(e.path("lastDeliveredAt").asText()).isEqualTo("2026-01-03T10:20:30Z");
                assertThat(e.path("eventTypes")).extracting(JsonNode::asText)
                        .containsExactlyInAnyOrder("team.event.created", "team.member.joined");
            } else {
                assertThat(e.path("id").asLong()).isEqualTo(untouched);
                assertThat(e.path("lastDeliveredAt").isNull()).isTrue();
                assertThat(e.path("eventTypes")).extracting(JsonNode::asText)
                        .containsExactly("team.schedule.updated");
            }
        }

        JsonNode single = data(mockMvc.perform(get("/api/webhooks/endpoints/{id}", delivered))
                .andExpect(status().isOk()));
        JsonNode updated = data(updateEndpoint(delivered, Map.of("name", "改名"))
                .andExpect(status().isOk()));
        for (JsonNode e : List.of(single, updated)) {
            assertThat(e.path("lastDeliveredAt").asText()).isEqualTo("2026-01-03T10:20:30Z");
            assertThat(e.path("failureCount").asInt()).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("配信ログの応答は、画面が読む項目名で種別・応答コード・状態・送信日時を返す")
    void 配信ログの項目名が画面と合う() throws Exception {
        long endpointId = createEndpoint("配信ログ", List.of("team.event.created"));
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
        assertThat(succeeded.path("eventType").asText()).isEqualTo("team.event.created");
        assertThat(succeeded.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(succeeded.path("statusCode").asInt()).isEqualTo(204);
        assertThat(succeeded.path("sentAt").asText()).startsWith("2026-01-03T10:20:30");
        JsonNode failed = logs.get(1);
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.has("statusCode")).isTrue();
        assertThat(failed.path("statusCode").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP_STATUS", "TIMEOUT", "INVALID_URL", "UNRESOLVED_HOST", "BLOCKED_ADDRESS", "TLS",
            "CONNECTION", "EXPIRED", "ENDPOINT_STOPPED", "NO_LONGER_DELIVERABLE"})
    @DisplayName("配信ログの応答は、保存した失敗の理由の識別子を failureReason で返す")
    void 失敗の理由の識別子を返す(String reason) throws Exception {
        assertThat(failureReasonOf(reason).asText()).isEqualTo(reason);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "送信先と通信できませんでした", "java.net.ConnectException: https://example.com"})
    @DisplayName("理由が無い・知らない値なら failureReason は null で、保存した文字列は出さない")
    void 知らない理由はnull(String stored) throws Exception {
        assertThat(failureReasonOf(stored).isNull()).isTrue();
    }

    private JsonNode failureReasonOf(String stored) throws Exception {
        long id = createEndpoint("理由", List.of());
        insertDeliveryLog(id, "2026-01-01 00:00:00");
        em.createNativeQuery("UPDATE webhook_delivery_logs SET error_message = :stored WHERE endpoint_id = :id")
                .setParameter("stored", stored).setParameter("id", id).executeUpdate();
        em.clear();
        JsonNode row = deliveries(id, "0", "1").path("data").get(0);
        assertThat(row.has("failureReason")).isTrue();
        return row.path("failureReason");
    }

    @Test
    @DisplayName("一覧の SQL 本数はエンドポイント数に比例しない")
    void 一覧はN1にならない() throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            createEndpoint("1件目", List.of("team.event.created"));
            data(listEndpoints()); // 機能フラグ等のキャッシュを温める
            long one = listStatementCount(stats, 1);
            createEndpoint("2件目", List.of("team.schedule.updated"));
            createEndpoint("3件目", List.of("team.member.joined"));
            long three = listStatementCount(stats, 3);

            assertThat(three).isEqualTo(one);
        } finally {
            stats.setStatisticsEnabled(wasEnabled);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 種別の検査（CMP-261225-1649）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @ValueSource(strings = {
            "team.post.published", "team.payment.received", "team.form.submitted",
            "organization.member.joined", "member.joined", "MEMBER_JOINED", "team.unknown", ""})
    @DisplayName("廃止した種別・別 scope の種別・未知の種別は、作成でも更新でも400 WEBHOOK_016 で、購読は変わらない")
    void 使えない種別は400(String eventType) throws Exception {
        postJson("/api/webhooks/endpoints", endpointBody("不正", List.of("team.member.joined", eventType)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_016"));
        assertThat(count("SELECT COUNT(*) FROM webhook_endpoints WHERE scope_id = :id", teamId)).isZero();

        long id = createEndpoint("更新対象", List.of("team.member.joined"));
        updateEndpoint(id, Map.of("name", "変わらない", "eventTypes", List.of(eventType)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_016"));
        em.clear();
        assertThat(subscriptionIds(id)).containsOnlyKeys("team.member.joined");
    }

    @Test
    @DisplayName("種別の一覧に null が混ざっていれば400 WEBHOOK_016")
    void nullの種別は400() throws Exception {
        postJson("/api/webhooks/endpoints", endpointBody("null", Arrays.asList("team.member.joined", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_016"));
    }

    @Test
    @DisplayName("組織の宛先は organization. の4種類を購読でき、team. の種別は400")
    void 組織は組織の種別だけを購読できる() throws Exception {
        Long orgId = insertOrganizationWithAdmin();
        List<String> keys = List.of("organization.member.joined", "organization.member.left",
                "organization.event.created", "organization.schedule.updated");
        Map<String, Object> body = endpointBody("組織", keys);
        body.put("scopeType", "ORGANIZATION");
        body.put("scopeId", orgId);

        postJson("/api/webhooks/endpoints", body)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.eventTypes", containsInAnyOrder(keys.toArray())));

        body.put("eventTypes", List.of("team.member.joined"));
        postJson("/api/webhooks/endpoints", body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_016"));
    }

    @Test
    @DisplayName("廃止種別の既存の購読は応答に出ず、古い画面が送り返してもエラーにならず、その保存で消える")
    void 既存の廃止種別は隠れて次の保存で消える() throws Exception {
        long id = createEndpoint("既存", List.of("team.member.joined"));
        insertSubscription(id, "team.post.published");
        insertSubscription(id, "team.payment.received");

        assertThat(data(listEndpoints()).get(0).path("eventTypes")).extracting(JsonNode::asText)
                .containsExactly("team.member.joined");
        mockMvc.perform(get("/api/webhooks/endpoints/{id}", id))
                .andExpect(jsonPath("$.data.eventTypes", contains("team.member.joined")));
        updateEndpoint(id, Map.of("name", "名前だけ"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes", contains("team.member.joined")));
        flushAndClear();
        assertThat(subscriptionIds(id)).as("種別を送らない保存では消さない").hasSize(3);

        // 購読していない廃止種別は、既存の廃止種別と一緒に送っても新規指定として拒否する
        updateEndpoint(id, Map.of("eventTypes", List.of("team.post.published", "team.form.submitted")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_016"));

        updateEndpoint(id, Map.of("eventTypes", List.of("team.member.left", "team.post.published")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eventTypes", contains("team.member.left")));
        flushAndClear();
        assertThat(subscriptionIds(id)).containsOnlyKeys("team.member.left");
    }

    // ═════════════════════════════════════════════════════════════════════
    // タイムアウト・自動停止・再開
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @CsvSource({"999,false", "1000,true", "30000,true", "30001,false"})
    @DisplayName("timeoutMs は 1000〜30000 だけを受け付ける（作成・更新とも）")
    void timeoutMsの範囲(int timeoutMs, boolean accepted) throws Exception {
        Map<String, Object> body = endpointBody("範囲", List.of());
        body.put("timeoutMs", timeoutMs);
        ResultActions created = postJson("/api/webhooks/endpoints", body);
        long id = createEndpoint("更新対象", List.of());
        ResultActions updated = updateEndpoint(id, Map.of("timeoutMs", timeoutMs));

        if (accepted) {
            created.andExpect(status().isCreated()).andExpect(jsonPath("$.data.timeoutMs").value(timeoutMs));
            updated.andExpect(status().isOk()).andExpect(jsonPath("$.data.timeoutMs").value(timeoutMs));
        } else {
            for (ResultActions rejected : List.of(created, updated)) {
                rejected.andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                        .andExpect(jsonPath("$.error.fieldErrors[0].field").value("timeoutMs"));
            }
        }
    }

    @Test
    @DisplayName("timeoutMs を省略した作成は、これまでどおり 10000 になる")
    void timeoutMsの既定値は変わらない() throws Exception {
        postJson("/api/webhooks/endpoints", endpointBody("既定", List.of()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.timeoutMs").value(10000));
    }

    @Test
    @DisplayName("自動停止・手動で無効にした宛先も一覧に残り、削除済みは出ない。応答に署名鍵は無い")
    void 無効な宛先も一覧に残る() throws Exception {
        long active = createEndpoint("有効", List.of());
        long autoDisabled = createEndpoint("自動停止", List.of());
        long manual = createEndpoint("手動で無効", List.of());
        long deleted = createEndpoint("削除", List.of());
        autoDisable(autoDisabled);
        updateEndpoint(manual, Map.of("isActive", false)).andExpect(status().isOk());
        mockMvc.perform(delete("/api/webhooks/endpoints/{id}", deleted)).andExpect(status().isNoContent());
        flushAndClear();

        JsonNode list = data(listEndpoints());

        assertThat(list).extracting(e -> e.path("id").asLong()).containsExactly(active, autoDisabled, manual);
        assertThat(list).extracting(e -> e.path("isActive").asBoolean()).containsExactly(true, false, false);
        assertThat(list).allSatisfy(e -> {
            assertThat(e.has("autoDisabledAt")).isTrue();
            assertThat(e.has("signingSecret")).isFalse();
        });
        assertThat(list.get(0).path("autoDisabledAt").isNull()).isTrue();
        assertThat(list.get(1).path("autoDisabledAt").asText()).isEqualTo("2026-01-03T10:20:30.123456Z");
        assertThat(list.get(1).path("failureCount").asInt()).isEqualTo(10);
        assertThat(list.get(2).path("autoDisabledAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("再開すると失敗回数と停止時刻が消える。有効な宛先に isActive=true を送っても失敗回数は残る")
    void 再開で失敗回数と停止時刻が消える() throws Exception {
        long id = createEndpoint("再開", List.of());
        autoDisable(id);

        updateEndpoint(id, Map.of("isActive", true))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isActive").value(true))
                .andExpect(jsonPath("$.data.failureCount").value(0))
                .andExpect(jsonPath("$.data.autoDisabledAt").value(nullValue()))
                .andExpect(jsonPath("$.data", not(hasKey("signingSecret"))));
        flushAndClear();
        assertThat(count("SELECT COUNT(*) FROM webhook_endpoints WHERE id = :id AND is_active = 1 "
                + "AND consecutive_failure_count = 0 AND auto_disabled_at IS NULL", id)).isEqualTo(1);

        em.createNativeQuery("UPDATE webhook_endpoints SET consecutive_failure_count = 3 WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        em.clear();
        updateEndpoint(id, Map.of("isActive", true, "name", "改名"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.failureCount").value(3));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 配信ログのページング・手動再送
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("配信ログは新しい順（同時刻は ID の新しい順）に DB 側で切り出し、再送の項目と全体件数を返す")
    void 配信ログはDB側でページングする() throws Exception {
        long id = createEndpoint("ページング", List.of());
        long other = createEndpoint("別の宛先", List.of());
        insertDeliveryLog(other, "2026-02-01 00:00:00");
        insertDeliveryLog(id, "2026-01-02 00:00:00");
        insertDeliveryLog(id, "2026-01-01 00:00:00");
        insertDeliveryLog(id, "2026-01-02 00:00:00");
        List<Long> ids = deliveryLogIds(id);
        em.createNativeQuery("UPDATE webhook_delivery_logs SET delivery_status = 'RETRYING', retry_count = 2, "
                        + "next_attempt_at = '2026-01-02 00:05:00.5' WHERE id = :id")
                .setParameter("id", ids.get(2)).executeUpdate();
        em.clear();

        JsonNode first = deliveries(id, "0", "2");
        assertThat(first.path("data")).extracting(e -> e.path("id").asLong())
                .containsExactly(ids.get(2), ids.get(0));
        JsonNode retrying = first.path("data").get(0);
        assertThat(retrying.path("retryCount").asInt()).isEqualTo(2);
        assertThat(retrying.path("nextAttemptAt").asText()).isEqualTo("2026-01-02T00:05:00.500Z");
        assertThat(first.path("data").get(1).path("nextAttemptAt").isNull()).isTrue();
        assertThat(first.path("data").get(1).has("nextAttemptAt")).isTrue();
        assertThat(first.path("meta").path("total").asLong()).isEqualTo(3);
        assertThat(first.path("meta").path("totalPages").asInt()).isEqualTo(2);

        assertThat(deliveries(id, "1", "2").path("data")).extracting(e -> e.path("id").asLong())
                .containsExactly(ids.get(1));
        assertThat(deliveries(id, "2", "2").path("data")).isEmpty();
    }

    @Test
    @DisplayName("配信ログの SQL 本数と読み込む行数は、総件数ではなく size で決まる")
    void 配信ログの読み込みは総件数に比例しない() throws Exception {
        long id = createEndpoint("件数", List.of());
        for (int i = 0; i < 12; i++) {
            insertDeliveryLog(id, "2026-01-01 00:00:" + (10 + i));
        }
        deliveries(id, "0", "2"); // 機能フラグ等のキャッシュを温める
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            em.clear();
            stats.clear();
            assertThat(deliveries(id, "0", "2").path("data")).hasSize(2);
            assertThat(stats.getEntityStatistics(WebhookDeliveryLogEntity.class.getName()).getLoadCount())
                    .isEqualTo(2);
            long small = stats.getPrepareStatementCount();
            em.clear();
            stats.clear();
            assertThat(deliveries(id, "0", "5").path("data")).hasSize(5);
            assertThat(stats.getPrepareStatementCount()).isEqualTo(small);
        } finally {
            stats.setStatisticsEnabled(wasEnabled);
        }
    }

    @Test
    @DisplayName("size は100件に丸め、負の page と 0 以下の size は400")
    void 配信ログのページ指定の境界() throws Exception {
        long id = createEndpoint("境界", List.of());

        assertThat(deliveries(id, "0", "100000").path("meta").path("size").asInt()).isEqualTo(100);
        for (String[] invalid : new String[][] {{"-1", "20"}, {"0", "0"}, {"2147483647", "100"}}) {
            mockMvc.perform(get("/api/webhooks/endpoints/{id}/deliveries", id)
                            .param("page", invalid[0]).param("size", invalid[1]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"));
        }
    }

    @Test
    @DisplayName("手動再送は同じ行・同じ event_id を送信待ちに戻し、続けて押した2回目は409")
    void 手動再送は同じ行を送信待ちに戻す() throws Exception {
        long id = createEndpoint("再送", List.of());
        insertDeliveryLog(id, "2026-01-01 00:00:00");
        long logId = deliveryLogIds(id).getFirst();
        em.createNativeQuery("UPDATE webhook_delivery_logs SET retry_count = 3, response_status = 500, "
                        + "error_message = '失敗' WHERE id = :id")
                .setParameter("id", logId).executeUpdate();
        Object eventId = em.createNativeQuery("SELECT event_id FROM webhook_delivery_logs WHERE id = :id")
                .setParameter("id", logId).getSingleResult();
        em.clear();

        retry(logId).andExpect(status().isOk());
        flushAndClear();
        Object[] row = (Object[]) em.createNativeQuery("SELECT event_id, delivery_status, retry_count, "
                        + "next_attempt_at IS NOT NULL, response_status, error_message "
                        + "FROM webhook_delivery_logs WHERE endpoint_id = :id")
                .setParameter("id", id).getSingleResult();
        assertThat(row[0]).isEqualTo(eventId);
        assertThat(row[1]).isEqualTo("PENDING");
        assertThat(((Number) row[2]).intValue()).isZero();
        assertThat(((Number) row[3]).intValue()).isEqualTo(1);
        assertThat(row[4]).isNull();
        assertThat(row[5]).isNull();

        retry(logId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_017"));
    }

    @ParameterizedTest
    @EnumSource(value = DeliveryStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "FAILED")
    @DisplayName("FAILED 以外の手動再送は409 WEBHOOK_017 で、行は変わらない")
    void FAILED以外の再送は409(DeliveryStatus status) throws Exception {
        long id = createEndpoint("状態", List.of());
        insertDeliveryLog(id, "2026-01-01 00:00:00");
        long logId = deliveryLogIds(id).getFirst();
        em.createNativeQuery("UPDATE webhook_delivery_logs SET delivery_status = :status, retry_count = 1 "
                        + "WHERE id = :id")
                .setParameter("status", status.name()).setParameter("id", logId).executeUpdate();

        retry(logId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_017"));

        assertThat(count("SELECT COUNT(*) FROM webhook_delivery_logs WHERE id = :id AND retry_count = 1 "
                + "AND next_attempt_at IS NULL", logId)).isEqualTo(1);
    }

    @Test
    @DisplayName("無効・削除済みの宛先の再送は409 WEBHOOK_018、存在しない配信ログは404")
    void 無効と削除済みの宛先の再送は409() throws Exception {
        long id = createEndpoint("無効", List.of());
        insertDeliveryLog(id, "2026-01-01 00:00:00");
        long logId = deliveryLogIds(id).getFirst();

        updateEndpoint(id, Map.of("isActive", false)).andExpect(status().isOk());
        flushAndClear();
        retry(logId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_018"));

        mockMvc.perform(delete("/api/webhooks/endpoints/{id}", id)).andExpect(status().isNoContent());
        flushAndClear();
        retry(logId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_018"));
        assertThat(count("SELECT COUNT(*) FROM webhook_delivery_logs WHERE id = :id "
                + "AND delivery_status = 'FAILED'", logId)).isEqualTo(1);

        retry(Long.MAX_VALUE).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_001"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 本文の形式
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("deliveryFormat は省略すると GENERIC、更新で省略・null にすると変わらず、作成・取得・一覧・更新の応答に載る")
    void 本文の形式の既定と変更() throws Exception {
        postJson("/api/webhooks/endpoints", endpointBody("省略", List.of())).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.deliveryFormat").value("GENERIC"));
        Map<String, Object> slack = endpointBody("Slack", List.of());
        slack.put("deliveryFormat", "SLACK");
        long id = data(postJson("/api/webhooks/endpoints", slack).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.deliveryFormat").value("SLACK"))).path("id").asLong();
        flushAndClear();

        updateEndpoint(id, Map.of("name", "改名")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deliveryFormat").value("SLACK"));
        Map<String, Object> explicitNull = new LinkedHashMap<>();
        explicitNull.put("deliveryFormat", null);
        updateEndpoint(id, explicitNull).andExpect(status().isOk());
        flushAndClear();
        listEndpoints().andExpect(jsonPath("$.data[*].deliveryFormat", contains("GENERIC", "SLACK")));

        updateEndpoint(id, Map.of("deliveryFormat", "GENERIC")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deliveryFormat").value("GENERIC"));
        flushAndClear();
        mockMvc.perform(get("/api/webhooks/endpoints/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("改名"))
                .andExpect(jsonPath("$.data.deliveryFormat").value("GENERIC"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"TEAMS\"", "\"slack\"", "\"\"", "1", "\"1\"", "{}"})
    @DisplayName("deliveryFormat の不正値は作成も更新も400で、何も変わらない")
    void 本文の形式の不正値は400(String json) throws Exception {
        long id = createEndpoint("元", List.of());
        JsonNode invalid = objectMapper.readTree(json);
        Map<String, Object> body = endpointBody("不正", List.of());
        body.put("deliveryFormat", invalid);

        postJson("/api/webhooks/endpoints", body).andExpect(status().isBadRequest());
        updateEndpoint(id, Map.of("name", "不正", "deliveryFormat", invalid)).andExpect(status().isBadRequest());
        flushAndClear();

        assertThat(count("SELECT COUNT(*) FROM webhook_endpoints WHERE scope_id = :id AND name = '元' "
                + "AND delivery_format = 'GENERIC'", teamId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM webhook_endpoints WHERE scope_id = :id", teamId)).isEqualTo(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一時停止
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("一時停止すると待ち行は送らずに終わり、すぐ再開しても戻らない。自動停止とは区別し、ほかの宛先は変えない")
    void 一時停止で待ち行を捨てる() throws Exception {
        long id = createEndpoint("止める", List.of());
        long other = createEndpoint("止めない", List.of());
        long pending = insertWaitingLog(id, "PENDING");
        long retrying = insertWaitingLog(id, "RETRYING");
        long succeeded = insertWaitingLog(id, "SUCCESS");
        long otherPending = insertWaitingLog(other, "PENDING");

        updateEndpoint(id, Map.of("name", "改名だけ")).andExpect(status().isOk());
        flushAndClear();
        assertThat(logStatus(pending)).as("止めない更新では捨てない").isEqualTo("PENDING/null");

        updateEndpoint(id, Map.of("isActive", false)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isActive").value(false))
                .andExpect(jsonPath("$.data.autoDisabledAt").value(nullValue()));
        flushAndClear();
        // 停止と入れ違いに記録された行（記録の側は、停止の前に宛先を読んでいることがある）
        long late = insertWaitingLog(id, "PENDING");
        updateEndpoint(id, Map.of("isActive", true)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isActive").value(true));
        flushAndClear();

        for (long log : List.of(pending, retrying, late)) {
            assertThat(logStatus(log)).isEqualTo("FAILED/ENDPOINT_STOPPED");
        }
        assertThat(count("SELECT COUNT(*) FROM webhook_delivery_logs WHERE endpoint_id = :id "
                + "AND next_attempt_at IS NOT NULL AND delivery_status = 'FAILED'", id)).isZero();
        assertThat(logStatus(succeeded)).isEqualTo("SUCCESS/null");
        assertThat(logStatus(otherPending)).isEqualTo("PENDING/null");
    }

    // ═════════════════════════════════════════════════════════════════════
    // テスト送信（送信の成功と本文は WebhookDeliveryFlowIT）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("内部のアドレスは送信時に拒否し、届かなくても200。応答は4項目だけで、URL も鍵も含まず、記録も残さない")
    void テスト送信は内部アドレスを拒否する() throws Exception {
        long id = createEndpoint("内部", List.of());
        em.createNativeQuery("UPDATE webhook_endpoints SET url = 'https://127.0.0.1:1/url-secret', is_active = 0, "
                + "signing_secret = 'key-secret', delivery_format = 'SLACK' WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        em.clear();

        String response = testSend(id).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(objectMapper.readTree(response).path("data")).isEqualTo(objectMapper.readTree("""
                {"success": false, "statusCode": null, "failureReason": "BLOCKED_ADDRESS", "deliveryFormat": "SLACK"}
                """));
        assertThat(response).doesNotContain("url-secret", "127.0.0.1", "key-secret");
        assertThat(count("SELECT COUNT(*) FROM webhook_delivery_logs WHERE endpoint_id = :id", id)).isZero();
        assertThat(count("SELECT consecutive_failure_count FROM webhook_endpoints WHERE id = :id", id)).isZero();
    }

    @Test
    @DisplayName("削除済み・存在しない宛先のテスト送信は404")
    void 削除済みの宛先へのテスト送信は404() throws Exception {
        long id = createEndpoint("削除", List.of());
        mockMvc.perform(delete("/api/webhooks/endpoints/{id}", id)).andExpect(status().isNoContent());
        flushAndClear();
        for (long missing : List.of(id, Long.MAX_VALUE)) {
            testSend(missing).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("WEBHOOK_001"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FEATURE_WEBHOOK_SYNC_ENABLED", ExtendedScopeClosed.CLOSURE_KEY})
    @DisplayName("2つの閉鎖キーのどちらか一方でも閉じていれば、テスト送信は403")
    void 閉鎖中はテスト送信できない(String closedKey) throws Exception {
        long id = createEndpoint("閉鎖", List.of());
        assertThat(em.createNativeQuery("UPDATE feature_flags SET is_enabled = 0 WHERE flag_key = :key")
                .setParameter("key", closedKey).executeUpdate()).isEqualTo(1);
        em.clear();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);

        testSend(id).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
    }

    @Test
    @DisplayName("テスト送信は宛先ごとに1分5回まで。6回目は429 WEBHOOK_012 で、別の宛先は巻き込まない")
    void テスト送信の回数制限() throws Exception {
        long id = createEndpoint("連打", List.of());
        long other = createEndpoint("別の宛先", List.of());
        Map<String, Long> counts = new HashMap<>();
        // テスト用の Redis はモックなので、数える処理だけを真似る
        when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString())).thenAnswer(call ->
                counts.merge(call.<List<String>>getArgument(1).getFirst().replaceAll(":\\d+$", ""), 1L, Long::sum));

        for (int i = 0; i < 5; i++) {
            testSend(id).andExpect(status().isOk());
        }
        testSend(id).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_012"));
        testSend(other).andExpect(status().isOk());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 受信 Webhook の URL（CMP-261225-1346 ①）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("受信 Webhook の作成応答だけが受信 URL を返し、その URL への送信を受け付ける。一覧は伏せ字だけ")
    void 作成応答の受信URLで受け付ける() throws Exception {
        JsonNode created = data(createIncoming().andExpect(status().isCreated()));
        long id = created.path("id").asLong();
        String token = created.path("token").asText();
        String url = created.path("webhookUrl").asText();
        assertThat(url).startsWith("http").endsWith("/api/v1/webhooks/incoming/" + token)
                .doesNotContain("//api");
        flushAndClear();

        mockMvc.perform(post(URI.create(url).getPath()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());
        flushAndClear();
        assertThat(count("SELECT COUNT(*) FROM incoming_webhook_tokens WHERE id = :id "
                + "AND last_used_at IS NOT NULL", id)).isEqualTo(1);

        String list = mockMvc.perform(get("/api/webhooks/incoming")
                        .param("scopeType", "TEAM").param("scopeId", teamId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0]", not(hasKey("webhookUrl"))))
                .andReturn().getResponse().getContentAsString();
        assertThat(list).doesNotContain(token);
    }

    // ═════════════════════════════════════════════════════════════════════
    // APIキーの有効期限（CMP-261225-1346 ④）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("有効期限に当日を選んだキーは、その日のうちは使え、選んだ日のまま表示される")
    void 当日が期限のキーは使える() throws Exception {
        LocalDate today = LocalDate.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
        JsonNode issued = data(issueApiKeyExpiring(today).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.expiresAt").value(today.toString())));
        flushAndClear();

        assertThat(apiKeyService.verifyApiKey(issued.path("rawKey").asText()).id())
                .isEqualTo(issued.path("id").asLong());
        listApiKeys().andExpect(jsonPath("$.data[0].expiresAt").value(today.toString()));
    }

    @Test
    @DisplayName("期限の翌日になったキーは WEBHOOK_011。修正前に発行したキー（0時で保存）も同じ扱い")
    void 期限の翌日は使えない() throws Exception {
        LocalDate today = LocalDate.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
        JsonNode issued = data(issueApiKeyExpiring(today).andExpect(status().isCreated()));
        flushAndClear();
        em.createNativeQuery("UPDATE api_keys SET expires_at = :at WHERE id = :id")
                .setParameter("at", today.minusDays(1).atStartOfDay())
                .setParameter("id", issued.path("id").asLong()).executeUpdate();
        em.clear();

        assertThatThrownBy(() -> apiKeyService.verifyApiKey(issued.path("rawKey").asText()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("WEBHOOK_011"));
    }

    @Test
    @DisplayName("過去の日付を期限にした発行は400 WEBHOOK_019 で、キーは作られない")
    void 過去の期限は400() throws Exception {
        issueApiKeyExpiring(LocalDate.now(UserZoneLocalDateTimeParser.SERVER_ZONE).minusDays(1))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("WEBHOOK_019"));
        assertThat(count("SELECT COUNT(*) FROM api_keys WHERE scope_id = :id", teamId)).isZero();
    }

    private ResultActions createIncoming() throws Exception {
        return postJson("/api/webhooks/incoming",
                Map.of("scopeType", "TEAM", "scopeId", teamId, "name", "受け口"));
    }

    private ResultActions issueApiKeyExpiring(LocalDate expiresAt) throws Exception {
        Map<String, Object> body = apiKeyBody("READ_ONLY");
        body.put("expiresAt", expiresAt.toString());
        return postJson("/api/api-keys", body);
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
                                + "VALUES (:eid, 'team.event.created', UUID(), '{}', 'FAILED', 0, :at, :at)")
                .setParameter("eid", endpointId)
                .setParameter("at", createdAt)
                .executeUpdate();
    }

    private JsonNode deliveries(long endpointId, String page, String size) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/api/webhooks/endpoints/{id}/deliveries", endpointId)
                        .param("page", page).param("size", size))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private ResultActions testSend(long endpointId) throws Exception {
        return mockMvc.perform(post("/api/webhooks/endpoints/{id}/test", endpointId));
    }

    private long insertWaitingLog(long endpointId, String deliveryStatus) {
        em.createNativeQuery("INSERT INTO webhook_delivery_logs (endpoint_id, event_type, event_id, request_payload, "
                        + "delivery_status, retry_count, next_attempt_at, created_at, updated_at) VALUES (:id, "
                        + "'team.member.joined', UUID(), '{}', :status, 0, NOW(6), NOW(), NOW())")
                .setParameter("id", endpointId).setParameter("status", deliveryStatus).executeUpdate();
        return deliveryLogIds(endpointId).getLast();
    }

    private String logStatus(long deliveryLogId) {
        return (String) em.createNativeQuery("SELECT CONCAT(delivery_status, '/', COALESCE(error_message, 'null')) "
                + "FROM webhook_delivery_logs WHERE id = :id").setParameter("id", deliveryLogId).getSingleResult();
    }

    private ResultActions retry(long deliveryLogId) throws Exception {
        return mockMvc.perform(post("/api/webhooks/deliveries/{id}/retry", deliveryLogId));
    }

    /** 作成順の配信ログ ID。 */
    private List<Long> deliveryLogIds(long endpointId) {
        List<?> ids = em.createNativeQuery(
                        "SELECT id FROM webhook_delivery_logs WHERE endpoint_id = :id ORDER BY id")
                .setParameter("id", endpointId).getResultList();
        return ids.stream().map(id -> ((Number) id).longValue()).toList();
    }

    /** 今の API では作れない購読行（廃止種別）を直接入れる。 */
    private void insertSubscription(long endpointId, String eventType) {
        em.createNativeQuery("INSERT INTO webhook_event_subscriptions "
                        + "(endpoint_id, event_type, created_at, updated_at) VALUES (:id, :type, NOW(), NOW())")
                .setParameter("id", endpointId).setParameter("type", eventType).executeUpdate();
    }

    private void autoDisable(long endpointId) {
        em.createNativeQuery("UPDATE webhook_endpoints SET is_active = 0, consecutive_failure_count = 10, "
                        + "auto_disabled_at = '2026-01-03 10:20:30.123456' WHERE id = :id")
                .setParameter("id", endpointId).executeUpdate();
        em.clear();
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

    /** 今の認証ユーザーが管理者の組織を作る。 */
    private Long insertOrganizationWithAdmin() {
        em.createNativeQuery("INSERT INTO organizations (name, slug, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, created_at, updated_at) VALUES ('WebhookContract 組織', "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), 'OTHER', 'PUBLIC', 'NONE', 1, 0, NOW(), NOW())")
                .executeUpdate();
        Long orgId = ((Number) em.createNativeQuery(
                "SELECT id FROM organizations WHERE name = 'WebhookContract 組織'").getSingleResult()).longValue();
        Long adminId = Long.valueOf(SecurityContextHolder.getContext().getAuthentication().getName());
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
        flushAndClear();
        return orgId;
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
