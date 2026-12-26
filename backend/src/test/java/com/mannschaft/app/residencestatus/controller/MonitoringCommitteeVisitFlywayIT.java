package com.mannschaft.app.residencestatus.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.SwitchableSqlObservation;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261224-1541: 訪問記録 API の契約を、Flyway 適用済みの実スキーマ・実認可・実 MySQL で検証する。
 *
 * <p>{@code subject_user_id} の NULL 可否・CHECK 制約・索引（ギャップロックの対象）はマイグレーションが正本なので、
 * Entity から作る共有スキーマではなく Flyway の基底を使う。同時要求が別々の取引で commit／rollback することを見るため、
 * テストはトランザクションで包まず、フィクスチャは自分で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-1541 訪問記録 API（Flyway 実スキーマ）")
class MonitoringCommitteeVisitFlywayIT extends AbstractFlywaySchemaIntegrationTest {

    private static final String VISITED_AT = "2026-12-20T10:30:00";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EncryptionService encryptionService;
    @Autowired private PlatformTransactionManager txManager;
    @PersistenceContext private EntityManager em;

    private long base;
    private Long orgId;
    private Long otherOrgId;
    private Long teamId;
    private Long adminId;
    private Long deputyId;
    private Long memberId;
    private Long otherAdminId;
    private Long subjectId;
    private Long unitId;
    private Long residentId;
    private Long residentWithoutAccountId;
    private Long otherOrgResidentId;
    private Long teamResidentId;
    private Long committeeId;
    private Long otherCommitteeId;

    @BeforeEach
    void setUp() {
        base = 4_000_000_000L + Math.floorMod(System.nanoTime(), 1_000_000_000L) * 10;
        orgId = base + 1;
        otherOrgId = base + 2;
        teamId = base + 3;
        adminId = base + 4;
        deputyId = base + 5;
        memberId = base + 6;
        otherAdminId = base + 7;
        subjectId = base + 8;
        for (Long id : List.of(orgId, otherOrgId)) {
            jdbc.update("INSERT INTO organizations (id, name, slug, created_at, updated_at) VALUES (?, ?, ?, NOW(), NOW())",
                    id, "訪問記録IT組織" + id, "visit-it-" + id);
        }
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            for (Long id : List.of(adminId, deputyId, memberId, otherAdminId, subjectId)) {
                MembershipTestHelper.insertActiveUser(em, id);
            }
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
            MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", null, orgId);
            MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", null, otherOrgId);
            for (Long id : List.of(adminId, deputyId, memberId)) {
                MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        });

        unitId = insertUnit("ORGANIZATION", null, orgId);
        residentId = insertResident(unitId, subjectId);
        residentWithoutAccountId = insertResident(unitId, null);
        otherOrgResidentId = insertResident(insertUnit("ORGANIZATION", null, otherOrgId), subjectId);
        teamResidentId = insertResident(insertUnit("TEAM", teamId, null), subjectId);
        committeeId = insertCommittee(orgId);
        otherCommitteeId = insertCommittee(otherOrgId);
    }

    @AfterEach
    void tearDown() {
        for (Long id : List.of(orgId, otherOrgId)) {
            jdbc.update("DELETE FROM monitoring_committee_visits WHERE organization_id = ?", id);
            jdbc.update("DELETE FROM succession_covenants WHERE organization_id = ?", id);
            jdbc.update("DELETE FROM committees WHERE organization_id = ?", id);
            jdbc.update("DELETE FROM dwelling_units WHERE organization_id = ?", id);
            jdbc.update("DELETE FROM user_roles WHERE organization_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE scope_type = 'ORGANIZATION' AND scope_id = ?", id);
            jdbc.update("DELETE FROM organizations WHERE id = ?", id);
        }
        jdbc.update("DELETE FROM dwelling_units WHERE team_id = ?", teamId);
        jdbc.update("DELETE FROM users WHERE id BETWEEN ? AND ?", base, base + 9);
    }

    // ───────────── サーバーが決める値 ─────────────

    @Test
    @DisplayName("対象者・住戸は台帳から、訪問者は操作者から決まり、本文の番号0は保存されない")
    void 対象者住戸訪問者はサーバーが決める() throws Exception {
        Map<String, Object> body = body(residentId);
        // 旧クライアントが送っていた番号0。本文に混ざっても採用しない
        body.put("subjectUserId", 0);
        body.put("visitorUserId", 0);
        body.put("dwellingUnitId", 0);
        body.put("consentCovenantId", UUID.randomUUID().toString());

        Response res = create(adminId, orgId, body);

        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        assertThat(res.data().path("subjectUserId").asLong()).isEqualTo(subjectId);
        assertThat(res.data().path("visitorUserId").asLong()).isEqualTo(adminId);
        assertThat(res.data().path("dwellingUnitId").asLong()).isEqualTo(unitId);
        assertThat(res.data().path("consentCovenantId").isNull()).as("同意の記録なしは null").isTrue();
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT subject_user_id, visitor_user_id, dwelling_unit_id, consent_covenant_id"
                        + " FROM monitoring_committee_visits WHERE organization_id = ?", orgId);
        assertThat(((Number) row.get("subject_user_id")).longValue()).isEqualTo(subjectId);
        assertThat(((Number) row.get("visitor_user_id")).longValue()).isEqualTo(adminId);
        assertThat(((Number) row.get("dwelling_unit_id")).longValue()).isEqualTo(unitId);
        assertThat(row.get("consent_covenant_id")).isNull();
    }

    @Test
    @DisplayName("アカウントの無い居住者は対象者 null で保存され、一覧・by-watcher でも返る")
    void アカウント無しの居住者は対象者nullで扱える() throws Exception {
        Response res = create(deputyId, orgId, body(residentWithoutAccountId));

        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        assertThat(res.data().path("subjectUserId").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitoring_committee_visits"
                + " WHERE organization_id = ? AND subject_user_id IS NULL", Long.class, orgId)).isEqualTo(1);
        for (String path : List.of("?committeeId=" + committeeId, "?residentRegistryId=" + residentWithoutAccountId,
                "/by-watcher/" + deputyId)) {
            Response list = perform(get(url(orgId) + path), adminId);
            assertThat(list.status()).as(path).isEqualTo(200);
            assertThat(list.data()).as(path).hasSize(1);
            assertThat(list.data().get(0).path("subjectUserId").isNull()).as(path).isTrue();
            assertThat(list.data().get(0).path("visitorUserId").asLong()).as(path).isEqualTo(deputyId);
        }
    }

    // ───────────── 存在・越境 ─────────────

    @Test
    @DisplayName("不在・別組織・チーム住戸の居住者はすべて同じ 404 RESIDENCE_STATUS_018")
    void 居住者の越境と不在は同じ404() throws Exception {
        Response missing = create(adminId, orgId, body(Long.MAX_VALUE));
        assertError(missing, 404, "RESIDENCE_STATUS_018");
        for (Long id : List.of(otherOrgResidentId, teamResidentId)) {
            Response res = create(adminId, orgId, body(id));
            assertError(res, 404, "RESIDENCE_STATUS_018");
            assertThat(res.json().path("error")).as("本文も不在と同じ").isEqualTo(missing.json().path("error"));
        }
        assertThat(visitCount()).isZero();
    }

    @Test
    @DisplayName("不在・別組織の委員会は同じ 404 RESIDENCE_STATUS_016")
    void 委員会の越境と不在は同じ404() throws Exception {
        for (Long id : List.of(Long.MAX_VALUE, otherCommitteeId)) {
            Map<String, Object> body = body(residentId);
            body.put("committeeId", id);
            assertError(create(adminId, orgId, body), 404, "RESIDENCE_STATUS_016");
        }
        assertThat(visitCount()).isZero();
    }

    // ───────────── 同意 ─────────────

    @Test
    @DisplayName("見守り同意を撤回済みで有効な同意が無ければ 409 RESIDENCE_STATUS_011")
    void 撤回済みは409() throws Exception {
        insertCovenant(residentId, "MONITORING_CONSENT", true);
        insertCovenant(residentId, "PRIVACY_CONSENT", false);

        assertError(create(adminId, orgId, body(residentId)), 409, "RESIDENCE_STATUS_011");
        assertThat(visitCount()).isZero();
    }

    @Test
    @DisplayName("有効な見守り同意があれば（過去の撤回があっても）その ID が入る")
    void 有効な同意のIDが入る() throws Exception {
        insertCovenant(residentId, "MONITORING_CONSENT", true);
        UUID active = insertCovenant(residentId, "MONITORING_CONSENT", false);

        Response res = create(adminId, orgId, body(residentId));

        assertThat(res.status()).as(res.raw()).isEqualTo(201);
        assertThat(res.data().path("consentCovenantId").asText()).isEqualTo(active.toString());
    }

    // ───────────── 重複 ─────────────

    @Test
    @DisplayName("同じ訪問の再送は 409 RESIDENCE_STATUS_019、訪問者か日時が違えば登録できる")
    void 重複は409() throws Exception {
        assertThat(create(adminId, orgId, body(residentId)).status()).isEqualTo(201);
        assertError(create(adminId, orgId, body(residentId)), 409, "RESIDENCE_STATUS_019");
        assertThat(create(deputyId, orgId, body(residentId)).status()).as("訪問者が違う").isEqualTo(201);
        Map<String, Object> later = body(residentId);
        later.put("visitedAt", "2026-12-20T10:31:00");
        assertThat(create(adminId, orgId, later).status()).as("日時が違う").isEqualTo(201);
        assertThat(visitCount()).isEqualTo(3);
    }

    @RepeatedTest(3)
    @DisplayName("2つの登録がともに重複確認を終えてから保存に進んでも1件だけ残り、他方は 409 RESIDENCE_STATUS_019")
    void 同時2要求で1件() throws Exception {
        // 両方が「まだ無い」と判断した後で INSERT に入る、二重登録が起きる順序をここで固定する
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        SwitchableSqlObservation.Observer observer = connection -> pauseBeforeInsert(connection, bothChecked);
        SwitchableSqlObservation.install(observer);
        try {
            assertOnlyOneSurvives(2);
        } finally {
            SwitchableSqlObservation.uninstall(observer);
        }
        assertThat(bothChecked.isBroken()).as("2つとも INSERT の直前まで進んだ").isFalse();
    }

    @RepeatedTest(3)
    @DisplayName("同じ登録が同時に6つ来ても1件だけ残り、500にならない")
    void 同時6要求で1件() throws Exception {
        assertOnlyOneSurvives(6);
    }

    // ───────────── 入力 ─────────────

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "met", "MET ", ""})
    @DisplayName("決まった7値以外の訪問結果は登録・更新とも 400")
    void 不正な訪問結果は400(String contactResult) throws Exception {
        Map<String, Object> body = body(residentId);
        body.put("contactResult", contactResult);
        assertError(create(adminId, orgId, body), 400, "COMMON_001");

        String id = create(adminId, orgId, body(residentId)).data().path("id").asText();
        assertError(update(id, Map.of("contactResult", contactResult)), 400, "COMMON_001");
    }

    @ParameterizedTest
    @ValueSource(strings = {"MET", "NO_RESPONSE", "MAILBOX_ABNORMAL", "METER_ABNORMAL", "NEIGHBOR_INFO", "REFUSED", "OTHER"})
    @DisplayName("7値はすべて登録できる")
    void 有効な訪問結果(String contactResult) throws Exception {
        Map<String, Object> body = body(residentId);
        body.put("contactResult", contactResult);
        assertThat(create(adminId, orgId, body).status()).isEqualTo(201);
    }

    @Test
    @DisplayName("メモは2000字まで登録・更新でき、2001字は 400")
    void 長すぎるメモは400() throws Exception {
        Map<String, Object> body = body(residentId);
        body.put("considerationMemo", "あ".repeat(2001));
        assertError(create(adminId, orgId, body), 400, "COMMON_001");

        body.put("considerationMemo", "あ".repeat(2000));
        Response ok = create(adminId, orgId, body);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        String id = ok.data().path("id").asText();
        assertError(update(id, Map.of("contactResult", "MET", "considerationMemo", "い".repeat(2001))), 400, "COMMON_001");
        Response updated = update(id, Map.of("contactResult", "OTHER", "considerationMemo", "い".repeat(2000)));
        assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
        assertThat(updated.data().path("considerationMemo").asText()).hasSize(2000);
    }

    // ───────────── 権限 ─────────────

    @Test
    @DisplayName("一般メンバー・他組織の管理者は 403。居住者の有無を応答から見分けられない")
    void 権限なしは403() throws Exception {
        for (Long actor : List.of(memberId, otherAdminId)) {
            Response existing = create(actor, orgId, body(residentId));
            Response missing = create(actor, orgId, body(Long.MAX_VALUE));
            assertThat(existing.status()).isEqualTo(403);
            assertThat(missing.status()).isEqualTo(403);
            assertThat(missing.json().path("error")).isEqualTo(existing.json().path("error"));
        }
        assertThat(visitCount()).isZero();
    }

    // ───────────── ヘルパー ─────────────

    /** 訪問記録の INSERT を準備する直前で、もう一方が同じ地点へ来るまで待たせる接続。 */
    private static Connection pauseBeforeInsert(Connection connection, CyclicBarrier barrier) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())
                            && ((String) args[0]).toLowerCase(Locale.ROOT).startsWith("insert into monitoring_committee_visits")) {
                        barrier.await(10, TimeUnit.SECONDS);
                    }
                    try {
                        return method.invoke(connection, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private void assertOnlyOneSurvives(int requests) throws Exception {
        CyclicBarrier start = new CyclicBarrier(requests);
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        List<Response> responses = new ArrayList<>();
        try {
            List<Future<Response>> futures = new ArrayList<>();
            for (int i = 0; i < requests; i++) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return create(adminId, orgId, body(residentId));
                }));
            }
            for (Future<Response> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(visitCount()).as("残る記録は1件だけ: %s", responses).isEqualTo(1);
        assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(1);
        assertThat(responses).filteredOn(r -> r.status() != 201).hasSize(requests - 1)
                .allSatisfy(r -> assertError(r, 409, "RESIDENCE_STATUS_019"));
    }

    private static void assertError(Response res, int status, String code) {
        assertThat(res.status()).as(res.raw()).isEqualTo(status);
        assertThat(res.json().path("error").path("code").asText()).isEqualTo(code);
    }

    private Map<String, Object> body(Long registryId) {
        Map<String, Object> body = new HashMap<>();
        body.put("committeeId", committeeId);
        body.put("residentRegistryId", registryId);
        body.put("visitedAt", VISITED_AT);
        body.put("contactResult", "MET");
        return body;
    }

    private Response create(Long actorId, Long organizationId, Map<String, Object> body) throws Exception {
        return perform(post(url(organizationId)).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)), actorId);
    }

    private Response update(String visitId, Map<String, Object> body) throws Exception {
        return perform(put(url(orgId) + "/" + visitId).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)), adminId);
    }

    private Response perform(MockHttpServletRequestBuilder request, Long actorId) throws Exception {
        var response = mockMvc.perform(request.with(SecurityMockMvcRequestPostProcessors.authentication(
                new UsernamePasswordAuthenticationToken(actorId.toString(), null, List.of())))).andReturn().getResponse();
        String raw = response.getContentAsString(StandardCharsets.UTF_8);
        return new Response(response.getStatus(), objectMapper.readTree(raw), raw);
    }

    private record Response(int status, JsonNode json, String raw) {
        JsonNode data() {
            return json.path("data");
        }
    }

    private static String url(Long organizationId) {
        return "/api/v1/organizations/" + organizationId + "/residence-status/monitoring-visits";
    }

    private long visitCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM monitoring_committee_visits WHERE organization_id = ?",
                Long.class, orgId);
    }

    private Long insertUnit(String scopeType, Long unitTeamId, Long unitOrganizationId) {
        jdbc.update("INSERT INTO dwelling_units (scope_type, team_id, organization_id, unit_number) VALUES (?, ?, ?, ?)",
                scopeType, unitTeamId, unitOrganizationId, "101");
        return jdbc.queryForObject("SELECT MAX(id) FROM dwelling_units", Long.class);
    }

    private Long insertResident(Long dwellingUnitId, Long userId) {
        jdbc.update("INSERT INTO resident_registry (dwelling_unit_id, user_id, resident_type, last_name, first_name, move_in_date)"
                        + " VALUES (?, ?, 'OWNER', ?, ?, '2026-01-01')",
                dwellingUnitId, userId, encryptionService.encrypt("訪問"), encryptionService.encrypt("太郎"));
        return jdbc.queryForObject("SELECT MAX(id) FROM resident_registry", Long.class);
    }

    private Long insertCommittee(Long organizationId) {
        jdbc.update("INSERT INTO committees (organization_id, name, status) VALUES (?, '見守り委員会', 'ACTIVE')",
                organizationId);
        return jdbc.queryForObject("SELECT MAX(id) FROM committees", Long.class);
    }

    private UUID insertCovenant(Long registryId, String type, boolean revoked) {
        UUID id = UUID.randomUUID();
        byte[] bytes = ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array();
        jdbc.update("INSERT INTO succession_covenants (id, organization_id, dwelling_unit_id, resident_registry_id,"
                        + " signer_user_id, covenant_type, covenant_version, pdf_s3_key, pdf_sha256,"
                        + " internal_signature_token, signed_at, revoked_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 'v1', 'k', ?, 't', '2026-02-01 00:00:00', ?)",
                bytes, orgId, unitId, registryId, subjectId, type, "0".repeat(64),
                revoked ? "2026-03-01 00:00:00" : null);
        return id;
    }
}
