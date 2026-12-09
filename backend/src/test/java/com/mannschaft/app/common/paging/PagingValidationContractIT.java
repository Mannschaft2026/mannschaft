package com.mannschaft.app.common.paging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.todo.TodoPriority;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261204-1815 第1段: ページング引数（page / size / limit / cursor）と一覧の status の入力検証契約（試練）。
 *
 * <p>実 Security フィルタ（基底の {@code @AutoConfigureMockMvc} 既定 = addFilters=true）・実認可 Bean・実 MySQL を通す。
 * 認可 Bean・DB はモックしない。基底 {@link AbstractMySqlIntegrationTest} の構成をそのまま継承する
 * （{@code @MockitoBean} / {@code @TestPropertySource} / addFilters=false は宣言しない）。</p>
 *
 * <p>受け入れ条件（陣立て書）との対応:</p>
 * <ul>
 *   <li>AC-1 全対象パスで page=-1・size=0・size=-5（limit 系は limit=0・-1）→ 400 COMMON_001、fieldErrors.field は API 名</li>
 *   <li>AC-2 管理監査ログ size=0 → 400、正しい size では totalPages が実数</li>
 *   <li>AC-3 巨大 page（2147483647、21474837&amp;size=100）→ 400（500 にならない）</li>
 *   <li>AC-4 型不一致（page=abc、size=1.5、page=99999999999）→ 400 COMMON_001（fieldErrors は空でよい）</li>
 *   <li>AC-5 範囲内 200、size=101 → meta.size=100、総件数超の page → 200 空、101 件投入で size=100000 → 100 件以下</li>
 *   <li>AC-6 権限なし・他テナント・存在しない ID に不正値 → 正値と同じ 403/404、未認証 401</li>
 *   <li>AC-7 events/todos 一覧の status=BOGUS → 400 COMMON_001</li>
 *   <li>AC-8 /users/me/audit-logs の limit=0・-1、cursor=abc → 400。同じ取得経路（getMyLogs）を通る
 *       /users/me/login-history も同じく 400（第1段で生じた挙動変化の固定）</li>
 *   <li>AC-14 Accept-Language / users.locale=en で英語メッセージ、入力値を含まない</li>
 * </ul>
 * <p>AC-9（error_reports 非記録）は {@link PagingValidationErrorReportIT} と {@link PagingValidationHandlerTest}、
 * AC-12（既存補正の固定）は {@link PagingBehaviorPinIT} が持つ。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261204-1815 ページング引数・status の入力検証契約（試練）")
class PagingValidationContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private TodoRepository todoRepository;

    @Autowired
    private ChartRecordRepository chartRecordRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private String teamSlug;
    private Long orgId;
    private Long otherTeamId;
    private Long otherOrgId;

    /** チーム・組織の MEMBER（カルテの顧客でもある）。 */
    private Long memberId;
    /** チーム・組織の ADMIN（監査ログ閲覧可）。 */
    private Long adminId;
    /** チーム・組織の MEMBER で users.locale=en。 */
    private Long memberEnId;
    /** どこにも所属しないログイン済みユーザー。 */
    private Long outsiderId;
    /** 他テナント（別チーム・別組織）の ADMIN。 */
    private Long foreignAdminId;
    /** SYSTEM_ADMIN。 */
    private Long sysAdminId;

    private Long eventId;
    private Long teamTodoId;
    private Long orgTodoId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamSlug = "pg-t-" + key;
        teamId = TeamOrgFixtureHelper.insertTeam(em, "ページング検証チーム", teamSlug);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "ページング検証組織", "pg-o-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "ページング他テナントチーム", "pg-ot-" + key);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "ページング他テナント組織", "pg-oo-" + key);

        memberId = saveUser("member", "ja");
        adminId = saveUser("admin", "ja");
        memberEnId = saveUser("member-en", "en");
        outsiderId = saveUser("outsider", "ja");
        foreignAdminId = saveUser("foreign", "ja");
        sysAdminId = saveUser("sysadmin", "ja");

        for (Long u : List.of(memberId, adminId, memberEnId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);

        eventId = saveEvent(EventScopeType.TEAM, teamId, "pg-ev-" + key);
        saveEvent(EventScopeType.ORGANIZATION, orgId, "pg-oev-" + key);
        teamTodoId = saveTodo(TodoScopeType.TEAM, teamId);
        orgTodoId = saveTodo(TodoScopeType.ORGANIZATION, orgId);

        chartRecordRepository.save(ChartRecordEntity.builder()
                .teamId(teamId).customerUserId(memberId).staffUserId(adminId)
                .visitDate(LocalDate.now()).chiefComplaint("ページング検証")
                .isSharedToCustomer(true)
                .build());

        for (int i = 0; i < 3; i++) {
            jdbcTemplate.update("INSERT INTO audit_logs (user_id, team_id, organization_id, event_type, created_at)"
                    + " VALUES (?, ?, ?, 'LOGIN_SUCCESS', NOW())", memberId, teamId, orgId);
        }
        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 対象パス（第1段）
    // ═════════════════════════════════════════════════════════════════════

    /** page / size 系の対象パス。viewer は正値で 200 になる利用者。 */
    private record PageTarget(String name, String path, Long viewer) {
    }

    /** limit 系の対象パス。 */
    private record LimitTarget(String name, String path, Long viewer) {
    }

    private List<PageTarget> pageTargets() {
        return List.of(
                new PageTarget("team events", "/api/v1/teams/" + teamId + "/events", memberId),
                new PageTarget("org events", "/api/v1/organizations/" + orgId + "/events", memberId),
                new PageTarget("event registrations", "/api/v1/events/" + eventId + "/registrations", memberId),
                new PageTarget("event tickets", "/api/v1/events/" + eventId + "/tickets", memberId),
                new PageTarget("event checkins", "/api/v1/events/" + eventId + "/checkins", memberId),
                new PageTarget("team todos", "/api/v1/teams/" + teamSlug + "/todos", memberId),
                new PageTarget("org todos", "/api/v1/organizations/" + orgId + "/todos", memberId),
                new PageTarget("team todo comments", "/api/v1/teams/" + teamSlug + "/todos/" + teamTodoId + "/comments", memberId),
                new PageTarget("org todo comments", "/api/v1/organizations/" + orgId + "/todos/" + orgTodoId + "/comments", memberId),
                new PageTarget("team todo memos", "/api/v1/teams/" + teamSlug + "/todos/" + teamTodoId + "/memos", memberId),
                new PageTarget("org todo memos", "/api/v1/organizations/" + orgId + "/todos/" + orgTodoId + "/memos", memberId),
                new PageTarget("team charts", "/api/v1/teams/" + teamId + "/charts", adminId),
                new PageTarget("customer charts", "/api/v1/teams/" + teamId + "/charts/customer/" + memberId, adminId),
                new PageTarget("my charts", "/api/v1/charts/me", memberId),
                new PageTarget("admin audit-logs", "/api/v1/admin/audit-logs", sysAdminId));
    }

    private List<LimitTarget> limitTargets() {
        return List.of(
                new LimitTarget("my audit-logs", "/api/v1/users/me/audit-logs", memberId),
                new LimitTarget("team audit-logs", "/api/v1/teams/" + teamId + "/audit-logs", adminId),
                new LimitTarget("org audit-logs", "/api/v1/organizations/" + orgId + "/audit-logs", adminId));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1 / AC-3 / AC-4 / AC-5
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: page=-1・size=0・size=-5 → 400 COMMON_001（field=page/size）")
    void AC1_pageとsizeの不正値_400() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (PageTarget t : pageTargets()) {
            expect400(soft, t.name(), t.path() + "?page=-1", t.viewer(), "page");
            expect400(soft, t.name(), t.path() + "?size=0", t.viewer(), "size");
            expect400(soft, t.name(), t.path() + "?size=-5", t.viewer(), "size");
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-1/AC-8: limit=0・limit=-1 → 400 COMMON_001（field=limit）")
    void AC1_limitの不正値_400() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (LimitTarget t : limitTargets()) {
            expect400(soft, t.name(), t.path() + "?limit=0", t.viewer(), "limit");
            expect400(soft, t.name(), t.path() + "?limit=-1", t.viewer(), "limit");
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-8: cursor=abc → 400 COMMON_001（field=cursor、500 にならない）")
    void AC8_不正なcursor_400() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (LimitTarget t : limitTargets()) {
            expect400(soft, t.name(), t.path() + "?cursor=abc", t.viewer(), "cursor");
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-3: 巨大 page（2147483647 / 21474837&size=100）→ 400（500 にならない）")
    void AC3_巨大なpage_400() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (PageTarget t : pageTargets()) {
            expect400(soft, t.name(), t.path() + "?page=2147483647", t.viewer(), "page");
            expect400(soft, t.name(), t.path() + "?page=21474837&size=100", t.viewer(), "page");
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-4: 型不一致（page=abc・size=1.5・page=99999999999）→ 400 COMMON_001（fieldErrors は空でよい）")
    void AC4_型不一致_400() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (PageTarget t : pageTargets()) {
            for (String q : List.of("?page=abc", "?size=1.5", "?page=99999999999")) {
                Outcome o = call(t.path() + q, t.viewer());
                soft.assertThat(o.status()).as(t.name() + q).isEqualTo(400);
                soft.assertThat(o.code()).as(t.name() + q).isEqualTo("COMMON_001");
            }
        }
        for (LimitTarget t : limitTargets()) {
            Outcome o = call(t.path() + "?limit=abc", t.viewer());
            soft.assertThat(o.status()).as(t.name() + "?limit=abc").isEqualTo(400);
            soft.assertThat(o.code()).as(t.name() + "?limit=abc").isEqualTo("COMMON_001");
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-5: 範囲内は 200、size=101 は meta.size=100 に丸め、総件数超の page は 200 空")
    void AC5_範囲内は200で上限超は丸める() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (PageTarget t : pageTargets()) {
            soft.assertThat(call(t.path() + "?page=0&size=1", t.viewer()).status()).as(t.name() + " size=1").isEqualTo(200);
            soft.assertThat(call(t.path() + "?page=0&size=100", t.viewer()).status()).as(t.name() + " size=100").isEqualTo(200);
            Outcome rounded = call(t.path() + "?page=0&size=101", t.viewer());
            soft.assertThat(rounded.status()).as(t.name() + " size=101").isEqualTo(200);
            soft.assertThat(rounded.json().path("meta").path("size").asInt()).as(t.name() + " meta.size").isEqualTo(100);
            Outcome beyond = call(t.path() + "?page=100000&size=20", t.viewer());
            soft.assertThat(beyond.status()).as(t.name() + " page=100000").isEqualTo(200);
            soft.assertThat(beyond.json().path("data").size()).as(t.name() + " page=100000 data").isZero();
        }
        for (LimitTarget t : limitTargets()) {
            Outcome ok = call(t.path() + "?limit=1", t.viewer());
            soft.assertThat(ok.status()).as(t.name() + " limit=1").isEqualTo(200);
            soft.assertThat(ok.json().path("data").size()).as(t.name() + " limit=1 data").isLessThanOrEqualTo(1);
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-5: events/todos に 101 件以上あっても size=100000 は 100 件以下")
    void AC5_101件以上でも巨大sizeは100件以下() throws Exception {
        for (int i = 0; i < 101; i++) {
            saveEvent(EventScopeType.TEAM, teamId, "pg-bulk-" + key + "-" + i);
            saveTodo(TodoScopeType.TEAM, teamId);
        }
        em.flush();
        em.clear();

        Outcome events = call("/api/v1/teams/" + teamId + "/events?size=100000", memberId);
        assertThat(events.status()).isEqualTo(200);
        assertThat(events.json().path("data").size()).isLessThanOrEqualTo(100);
        assertThat(events.json().path("meta").path("size").asInt()).isEqualTo(100);
        assertThat(events.json().path("meta").path("total").asLong()).isGreaterThan(100);

        Outcome todos = call("/api/v1/teams/" + teamSlug + "/todos?size=100000", memberId);
        assertThat(todos.status()).isEqualTo(200);
        assertThat(todos.json().path("data").size()).isLessThanOrEqualTo(100);
        assertThat(todos.json().path("meta").path("size").asInt()).isEqualTo(100);
        assertThat(todos.json().path("meta").path("total").asLong()).isGreaterThan(100);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2: 管理監査ログ
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2: 管理監査ログ size=0 → 400（totalPages=2147483647 にならない）、正しい size では totalPages が実数")
    void AC2_管理監査ログのsize0は400で正値のtotalPagesは実数() throws Exception {
        String base = "/api/v1/admin/audit-logs?teamId=" + teamId;
        Outcome zero = call(base + "&size=0", sysAdminId);
        assertThat(zero.status()).isEqualTo(400);
        assertThat(zero.code()).isEqualTo("COMMON_001");
        assertThat(zero.body()).doesNotContain("2147483647");

        Outcome two = call(base + "&size=2", sysAdminId);
        assertThat(two.status()).isEqualTo(200);
        assertThat(two.json().path("meta").path("total").asLong()).isEqualTo(3);
        assertThat(two.json().path("meta").path("totalPages").asInt()).isEqualTo(2);
        assertThat(two.json().path("data").size()).isEqualTo(2);

        Outcome second = call(base + "&size=2&page=1", sysAdminId);
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.json().path("data").size()).isEqualTo(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6: 認可が先、検証が後
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-6: 権限なし・他テナント・存在しない ID に不正値 → 正値と同じ 403/404、未認証は 401")
    void AC6_権限なしと他テナントは不正値でも正値と同じ403か404() throws Exception {
        List<String[]> denied = new ArrayList<>();
        // {名前, パス}（viewer は outsider / foreignAdmin で両方試す）
        denied.add(new String[]{"team events", "/api/v1/teams/" + teamId + "/events"});
        denied.add(new String[]{"org events", "/api/v1/organizations/" + orgId + "/events"});
        denied.add(new String[]{"event registrations", "/api/v1/events/" + eventId + "/registrations"});
        denied.add(new String[]{"event tickets", "/api/v1/events/" + eventId + "/tickets"});
        denied.add(new String[]{"event checkins", "/api/v1/events/" + eventId + "/checkins"});
        denied.add(new String[]{"team todos", "/api/v1/teams/" + teamSlug + "/todos"});
        denied.add(new String[]{"org todos", "/api/v1/organizations/" + orgId + "/todos"});
        denied.add(new String[]{"team todo comments", "/api/v1/teams/" + teamSlug + "/todos/" + teamTodoId + "/comments"});
        denied.add(new String[]{"org todo comments", "/api/v1/organizations/" + orgId + "/todos/" + orgTodoId + "/comments"});
        denied.add(new String[]{"team todo memos", "/api/v1/teams/" + teamSlug + "/todos/" + teamTodoId + "/memos"});
        denied.add(new String[]{"org todo memos", "/api/v1/organizations/" + orgId + "/todos/" + orgTodoId + "/memos"});
        denied.add(new String[]{"team charts", "/api/v1/teams/" + teamId + "/charts"});
        denied.add(new String[]{"customer charts", "/api/v1/teams/" + teamId + "/charts/customer/" + memberId});
        denied.add(new String[]{"admin audit-logs", "/api/v1/admin/audit-logs"});
        denied.add(new String[]{"team audit-logs", "/api/v1/teams/" + teamId + "/audit-logs"});
        denied.add(new String[]{"org audit-logs", "/api/v1/organizations/" + orgId + "/audit-logs"});
        // 存在しない ID
        denied.add(new String[]{"missing team events", "/api/v1/teams/" + MISSING_ID + "/events"});
        denied.add(new String[]{"missing event registrations", "/api/v1/events/" + MISSING_ID + "/registrations"});
        denied.add(new String[]{"missing event tickets", "/api/v1/events/" + MISSING_ID + "/tickets"});
        denied.add(new String[]{"missing event checkins", "/api/v1/events/" + MISSING_ID + "/checkins"});
        denied.add(new String[]{"missing team todo comments", "/api/v1/teams/" + teamSlug + "/todos/" + MISSING_ID + "/comments"});
        denied.add(new String[]{"missing org todo memos", "/api/v1/organizations/" + orgId + "/todos/" + MISSING_ID + "/memos"});
        denied.add(new String[]{"missing team audit-logs", "/api/v1/teams/" + MISSING_ID + "/audit-logs"});

        List<String> invalidQueries = List.of(
                "?page=-1", "?size=0", "?size=-5", "?page=2147483647", "?limit=0", "?limit=-1", "?cursor=abc",
                "?status=BOGUS");

        SoftAssertions soft = new SoftAssertions();
        for (String[] d : denied) {
            for (Long viewer : List.of(outsiderId, foreignAdminId)) {
                Outcome baseline = call(d[1], viewer);
                soft.assertThat(baseline.status()).as(d[0] + " 正値 viewer=" + viewer + " は 403/404 のはず")
                        .isIn(403, 404);
                for (String q : invalidQueries) {
                    Outcome o = call(d[1] + q, viewer);
                    soft.assertThat(o.status()).as(d[0] + q + " viewer=" + viewer).isEqualTo(baseline.status());
                    soft.assertThat(o.code()).as(d[0] + q + " viewer=" + viewer).isEqualTo(baseline.code());
                }
            }
            for (String q : List.of("", "?page=-1", "?size=0", "?limit=0", "?cursor=abc")) {
                soft.assertThat(callAnonymous(d[1] + q).status()).as(d[0] + q + " 未認証").isEqualTo(401);
            }
        }
        // 自分自身のスコープしか見えない系は未認証 401 のみ
        for (String p : List.of("/api/v1/charts/me", "/api/v1/users/me/audit-logs")) {
            for (String q : List.of("", "?page=-1", "?limit=0", "?cursor=abc")) {
                soft.assertThat(callAnonymous(p + q).status()).as(p + q + " 未認証").isEqualTo(401);
            }
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-6（CMP-261205-2113）: 同一チームの MEMBER（カルテ管理権限なし）が team/顧客別カルテへ不正値 → 正値と同じ 403（検証より認可が先）")
    void AC6_カルテ管理権限のないMEMBERは不正値でも403() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (String path : List.of("/api/v1/teams/" + teamId + "/charts",
                "/api/v1/teams/" + teamId + "/charts/customer/" + memberId)) {
            soft.assertThat(call(path, memberId).status()).as(path + " 正値").isEqualTo(403);
            for (String q : List.of("?page=-1", "?size=0", "?page=2147483647")) {
                soft.assertThat(call(path + q, memberId).status()).as(path + q + " MEMBER").isEqualTo(403);
            }
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-6: 同一テナントの MEMBER（ADMIN でない）が team/org 監査ログへ limit=0 等 → 正値と同じ 403")
    void AC6_同一テナントのMEMBERは監査ログへ不正値でも403() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (String path : List.of("/api/v1/teams/" + teamId + "/audit-logs",
                "/api/v1/organizations/" + orgId + "/audit-logs")) {
            soft.assertThat(call(path, memberId).status()).as(path + " 正値").isEqualTo(403);
            for (String q : List.of("?limit=0", "?limit=-1", "?cursor=abc")) {
                Outcome o = call(path + q, memberId);
                soft.assertThat(o.status()).as(path + q + " MEMBER").isEqualTo(403);
                soft.assertThat(o.code()).as(path + q + " MEMBER").isNotEqualTo("COMMON_001");
            }
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-6: 所属メンバーが存在しない todo の comments/memos・存在しない eventId に page=-1 → 正値と同じ 404")
    void AC6_所属メンバーが存在しないIDへ不正値でも404() throws Exception {
        List<String> missing = List.of(
                "/api/v1/teams/" + teamSlug + "/todos/" + MISSING_ID + "/comments",
                "/api/v1/organizations/" + orgId + "/todos/" + MISSING_ID + "/comments",
                "/api/v1/teams/" + teamSlug + "/todos/" + MISSING_ID + "/memos",
                "/api/v1/organizations/" + orgId + "/todos/" + MISSING_ID + "/memos",
                "/api/v1/events/" + MISSING_ID + "/registrations",
                "/api/v1/events/" + MISSING_ID + "/tickets",
                "/api/v1/events/" + MISSING_ID + "/checkins");
        SoftAssertions soft = new SoftAssertions();
        for (String path : missing) {
            Outcome baseline = call(path, memberId);
            soft.assertThat(baseline.status()).as(path + " 正値").isEqualTo(404);
            for (String q : List.of("?page=-1", "?size=0", "?page=2147483647")) {
                Outcome o = call(path + q, memberId);
                soft.assertThat(o.status()).as(path + q + " member").isEqualTo(404);
                soft.assertThat(o.code()).as(path + q + " member").isEqualTo(baseline.code());
            }
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-8（挙動変化の固定）: /users/me/login-history も limit=0・負数・不正 cursor → 400、正値は 200")
    void AC8_ログイン履歴もlimitとcursorの不正値は400() throws Exception {
        String path = "/api/v1/users/me/login-history";
        SoftAssertions soft = new SoftAssertions();
        expect400(soft, "login-history", path + "?limit=0", memberId, "limit");
        expect400(soft, "login-history", path + "?limit=-1", memberId, "limit");
        expect400(soft, "login-history", path + "?cursor=abc", memberId, "cursor");
        expect400(soft, "login-history", path + "?cursor=-5", memberId, "cursor");
        soft.assertThat(call(path, memberId).status()).as("既定 limit").isEqualTo(200);
        Outcome capped = call(path + "?limit=1", memberId);
        soft.assertThat(capped.status()).as("limit=1").isEqualTo(200);
        soft.assertThat(capped.json().path("data").size()).as("limit=1 data").isLessThanOrEqualTo(1);
        soft.assertThat(call(path + "?limit=100000", memberId).status()).as("上限超は丸めて 200").isEqualTo(200);
        soft.assertThat(callAnonymous(path + "?limit=0").status()).as("未認証").isEqualTo(401);
        soft.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7: status=BOGUS
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7: events/todos 一覧で status=BOGUS → 400 COMMON_001（field=status）、正しい status は 200")
    void AC7_未定義のstatus_400() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        Map<String, String> lists = Map.of(
                "team events", "/api/v1/teams/" + teamId + "/events",
                "org events", "/api/v1/organizations/" + orgId + "/events",
                "event registrations", "/api/v1/events/" + eventId + "/registrations",
                "team todos", "/api/v1/teams/" + teamSlug + "/todos",
                "org todos", "/api/v1/organizations/" + orgId + "/todos");
        for (Map.Entry<String, String> e : lists.entrySet()) {
            expect400(soft, e.getKey(), e.getValue() + "?status=BOGUS", memberId, "status");
            expect400(soft, e.getKey(), e.getValue() + "?status=open", memberId, "status");
        }
        soft.assertThat(call(lists.get("team events") + "?status=" + EventStatus.REGISTRATION_OPEN, memberId).status())
                .isEqualTo(200);
        soft.assertThat(call(lists.get("team todos") + "?status=" + TodoStatus.OPEN, memberId).status()).isEqualTo(200);
        soft.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-14: 多言語
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-14: locale=en の利用者には英語の fieldErrors.message を返し、入力値を含めない")
    void AC14_英語利用者には英語メッセージで入力値を含めない() throws Exception {
        Map<String, String[]> cases = Map.of(
                "/api/v1/teams/" + teamId + "/events?page=-7", new String[]{"page", "Specify an integer of 0 or greater.", "-7"},
                "/api/v1/teams/" + teamId + "/events?size=-7", new String[]{"size", "Specify an integer of 1 or greater.", "-7"},
                "/api/v1/teams/" + teamId + "/events?page=2147483647", new String[]{"page", "The page number is too large.", "2147483647"},
                "/api/v1/users/me/audit-logs?limit=-7", new String[]{"limit", "Specify an integer of 1 or greater.", "-7"},
                "/api/v1/users/me/audit-logs?cursor=abc", new String[]{"cursor", "The cursor format is invalid.", "abc"});
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, String[]> e : cases.entrySet()) {
            Outcome o = outcome(mockMvc.perform(get(e.getKey()).header("Accept-Language", "en")
                    .with(user(memberEnId.toString()))).andReturn());
            soft.assertThat(o.status()).as(e.getKey()).isEqualTo(400);
            JsonNode fe = o.json().path("error").path("fieldErrors");
            soft.assertThat(fe.size()).as(e.getKey() + " fieldErrors").isEqualTo(1);
            soft.assertThat(fe.path(0).path("field").asText()).as(e.getKey()).isEqualTo(e.getValue()[0]);
            soft.assertThat(fe.path(0).path("message").asText()).as(e.getKey()).isEqualTo(e.getValue()[1]);
            soft.assertThat(o.body()).as(e.getKey() + " 入力値を含めない").doesNotContain(e.getValue()[2] + "\"")
                    .doesNotContain("value=" + e.getValue()[2]);
            soft.assertThat(fe.path(0).path("message").asText()).as(e.getKey() + " 入力値を含めない")
                    .doesNotContain(e.getValue()[2]);
        }
        soft.assertAll();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    private record Outcome(int status, String code, String body, JsonNode json) {
    }

    private void expect400(SoftAssertions soft, String name, String url, Long viewer, String field) throws Exception {
        Outcome o = call(url, viewer);
        soft.assertThat(o.status()).as(name + " " + url + " status").isEqualTo(400);
        soft.assertThat(o.code()).as(name + " " + url + " code").isEqualTo("COMMON_001");
        JsonNode fe = o.json().path("error").path("fieldErrors");
        soft.assertThat(fe.size()).as(name + " " + url + " fieldErrors 件数").isEqualTo(1);
        soft.assertThat(fe.path(0).path("field").asText()).as(name + " " + url + " field").isEqualTo(field);
    }

    private Outcome call(String url, Long viewer) throws Exception {
        MockHttpServletRequestBuilder req = get(url).with(user(viewer.toString()));
        return outcome(mockMvc.perform(req).andReturn());
    }

    private Outcome callAnonymous(String url) throws Exception {
        return outcome(mockMvc.perform(get(url)).andReturn());
    }

    private Outcome outcome(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        JsonNode json = body.isBlank() ? objectMapper.createObjectNode() : safeRead(body);
        String code = json.path("error").path("code").asText(null);
        return new Outcome(r.getResponse().getStatus(), code, body, json);
    }

    private JsonNode safeRead(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            return objectMapper.createObjectNode();
        }
    }

    private Long saveUser(String role, String locale) {
        UserEntity entity = UserEntity.builder().email("paging-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("ページング " + role).isSearchable(true)
                .locale(locale).timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }

    private Long saveEvent(EventScopeType scopeType, Long scopeId, String slug) {
        return eventRepository.save(EventEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).slug(slug)
                .status(EventStatus.REGISTRATION_OPEN)
                .visibility(EventVisibility.MEMBERS_ONLY)
                .isApprovalRequired(false)
                .maxCapacity(100)
                .build()).getId();
    }

    private Long saveTodo(TodoScopeType scopeType, Long scopeId) {
        return todoRepository.save(TodoEntity.builder()
                .scopeType(scopeType).scopeId(scopeId)
                .title("ページング検証 TODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(memberId)
                .build()).getId();
    }
}
