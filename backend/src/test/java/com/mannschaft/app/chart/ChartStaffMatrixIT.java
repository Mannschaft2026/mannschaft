package com.mannschaft.app.chart;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0105: カルテの担当者に「担当者になれない人」がどの経路でも入らないことの総当たり検証
 * （実 MySQL + 実 Spring MVC）。
 *
 * <p>舞台: チーム A（検証対象）・チーム B（A と同じ組織 O に加盟）、組織 O、他テナント T（別組織とそのチーム）。
 * 役割 × 状態のセルごとに担当者候補（subject）を 1 人作り、経路（作成・更新〔変更／不変更／null／省略〕・コピー・
 * 担当者候補 API）を通す。期待は全セルで
 * 「候補 API に出る ⇔ 作成・更新（変更・不変更）・コピーが通る ⇔ 役割が A の ADMIN / DEPUTY_ADMIN かつ状態が在籍」。
 * 不適格は 422 CHART_022 で行が変わらない（作成・コピーは行が増えず、更新は担当者も本文も変わらない）。
 * null・省略は担当者なしとして常に通る（裁可 1）。</p>
 *
 * <p>更新は送られた staffUserId が null でなければ、変えていなくても毎回検証する（マスター裁定 2026-12-15）。</p>
 *
 * <p>CMP-261216-1048: 担当スタッフの権限（SERVE_AS_STAFF）をチームの MEMBER 向け権限グループで持つ在籍中の MEMBER も
 * 担当者になれる。権限の行（対象ロール・論理削除・他チーム・組織・SUPPORTER）を役割として総当たりに加える。
 * 権限カタログは {@code ddl-auto=create} で空なので、権限の行はテストで投入する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0105 カルテ担当者の総当たり（役割 × 状態 × 経路）")
class ChartStaffMatrixIT extends AbstractMySqlIntegrationTest {

    private static final Long MISSING_USER_ID = 999_999_999L;
    private static final String CHIEF = "CHARTMX 主訴";
    private static final String SERVE_AS_STAFF = "SERVE_AS_STAFF";

    /** 担当者候補の役割。 */
    enum Role {
        /** チーム A に MEMBER 種別で在籍する ADMIN */
        ADMIN(true, true),
        /** チーム A の DEPUTY_ADMIN（MANAGE_CHARTS あり） */
        DEPUTY_WITH_MANAGE_CHARTS(true, true),
        /** チーム A の DEPUTY_ADMIN（MANAGE_CHARTS なし。担当者にはなれる） */
        DEPUTY_WITHOUT_MANAGE_CHARTS(true, true),
        /** チーム A の MEMBER */
        MEMBER(true, false),
        /** チーム A の SUPPORTER */
        SUPPORTER(true, false),
        /** チーム A に SUPPORTER 種別で在籍し、明示の ADMIN ロールを持つ */
        SUPPORTER_WITH_ADMIN(true, false),
        /** 組織 O にだけ在籍する組織の ADMIN */
        ORG_ONLY_ADMIN(true, false),
        /** 所属の無い SYSTEM_ADMIN */
        SYSTEM_ADMIN(false, false),
        /** チーム A に MEMBER で在籍する SYSTEM_ADMIN（チームの管理ロールは無い） */
        SYSTEM_ADMIN_TEAM_MEMBER(true, false),
        /** チーム A の GUEST（在籍なし） */
        GUEST(false, false),
        /** 在籍の無い、user_roles だけが残る A の ADMIN */
        ROLE_ONLY_ADMIN(false, false),
        /** チーム B の ADMIN */
        TEAM_B_ADMIN(true, false),
        /** 他テナント T のチームの ADMIN */
        TENANT_T_ADMIN(true, false),
        /** チーム A の MEMBER＋A の MEMBER 向けグループ（SERVE_AS_STAFF を含む） */
        MEMBER_WITH_STAFF_GROUP(true, true),
        /** チーム A の MEMBER＋A の MEMBER 向けグループ 2 つ（どちらも SERVE_AS_STAFF を含む。候補には 1 回だけ出る） */
        MEMBER_WITH_TWO_STAFF_GROUPS(true, true),
        /** チーム A の MEMBER＋A の MEMBER 向けグループ（SERVE_AS_STAFF を含まない） */
        MEMBER_WITH_GROUP_WITHOUT_STAFF(true, false),
        /** チーム A の MEMBER＋A の DEPUTY_ADMIN 向けグループ（SERVE_AS_STAFF を含む。降格後に残った割当） */
        MEMBER_WITH_DEPUTY_TARGET_STAFF_GROUP(true, false),
        /** チーム A の MEMBER＋論理削除済みの A の MEMBER 向けグループ（SERVE_AS_STAFF を含む） */
        MEMBER_WITH_DELETED_STAFF_GROUP(true, false),
        /** チーム A の MEMBER＋チーム B の MEMBER 向けグループ（SERVE_AS_STAFF を含む） */
        MEMBER_WITH_TEAM_B_STAFF_GROUP(true, false),
        /** チーム A の MEMBER＋組織 O の MEMBER 向けグループ（SERVE_AS_STAFF を含む。組織のグループは数えない） */
        MEMBER_WITH_ORG_STAFF_GROUP(true, false),
        /** チーム A の SUPPORTER＋A の MEMBER 向けグループ（SERVE_AS_STAFF を含む） */
        SUPPORTER_WITH_STAFF_GROUP(true, false);

        final boolean hasMembership;
        final boolean eligibleRole;

        Role(boolean hasMembership, boolean eligibleRole) {
            this.hasMembership = hasMembership;
            this.eligibleRole = eligibleRole;
        }
    }

    /** 担当者候補の状態。 */
    enum State {
        ACTIVE, LEFT, ARCHIVED_MEMBERSHIP, FROZEN, WITHDRAWING, SOFT_DELETED;

        boolean needsMembership() {
            return this == LEFT || this == ARCHIVED_MEMBERSHIP;
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ChartRecordRepository chartRecordRepository;
    @Autowired private ScopeContentAccessGate scopeContentAccessGate;

    @PersistenceContext private EntityManager em;

    private Long teamA;
    private Long teamB;
    private Long orgO;
    private Long orgT;
    private Long teamT;
    private Long operator;
    private Long customer;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        teamA = insertTeam("CHARTMX A " + suffix);
        teamB = insertTeam("CHARTMX B " + suffix);
        orgO = insertOrganization("CHARTMX O " + suffix);
        linkTeamToOrganization(teamA, orgO);
        linkTeamToOrganization(teamB, orgO);
        orgT = insertOrganization("CHARTMX T " + suffix);
        teamT = insertTeam("CHARTMX T-team " + suffix);
        linkTeamToOrganization(teamT, orgT);

        operator = insertUser("chartmx-operator");
        MembershipTestHelper.insertMembership(em, operator, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, operator, "ADMIN", teamA, null);

        customer = insertUser("chartmx-customer");
        MembershipTestHelper.insertMembership(em, customer, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    static Stream<Arguments> cells() {
        List<Arguments> cells = new ArrayList<>();
        for (Role role : Role.values()) {
            for (State state : State.values()) {
                if (state.needsMembership() && !role.hasMembership) {
                    continue;
                }
                cells.add(Arguments.of(role, state));
            }
        }
        return cells.stream();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 総当たり
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cells")
    @DisplayName("候補 API に出る ⇔ 作成・更新・コピーが通る（不適格は 422 CHART_022 で行が不変）")
    void matrix(Role role, State state) throws Exception {
        Long subject = createSubject(role, state, "chartmx-" + role.name().toLowerCase() + "-" + state.name().toLowerCase());
        boolean expected = role.eligibleRole && state == State.ACTIVE;
        assertCell(role + " × " + state, subject, expected);
    }

    @Test
    @DisplayName("物理削除（存在しない利用者 ID）は候補に出ず、作成・更新・コピーは 422 CHART_022")
    void matrix_missingUser() throws Exception {
        assertCell("存在しない利用者 ID", MISSING_USER_ID, false);
    }

    @Test
    @DisplayName("候補 API の結果は、全セルの利用者を一度に置いた舞台で isActiveTeamStaff が真の人と完全一致する")
    void candidates_exactlyMatchGate() throws Exception {
        Map<Long, Boolean> expectedByUser = new LinkedHashMap<>();
        expectedByUser.put(operator, true);
        expectedByUser.put(customer, false);
        cells().forEach(args -> {
            Role role = (Role) args.get()[0];
            State state = (State) args.get()[1];
            Long id = createSubject(role, state, "chartmx-all-" + role.name().toLowerCase() + "-" + state.name().toLowerCase());
            expectedByUser.put(id, role.eligibleRole && state == State.ACTIVE);
        });
        em.flush();
        em.clear();

        setAuth(operator);
        Set<Long> candidates = candidateIds();
        Set<Long> expected = expectedByUser.entrySet().stream().filter(Map.Entry::getValue)
                .map(Map.Entry::getKey).collect(Collectors.toSet());
        Set<Long> byGate = expectedByUser.keySet().stream()
                .filter(id -> scopeContentAccessGate.isActiveTeamStaff(id, teamA)).collect(Collectors.toSet());
        assertThat(candidates).as("候補 API = 役割・状態からの期待").isEqualTo(expected);
        assertThat(candidates).as("候補 API = isActiveTeamStaff が真の人").isEqualTo(byGate);
    }

    @Test
    @DisplayName("候補 API は表示名を返す")
    void candidates_returnDisplayName() throws Exception {
        setAuth(operator);
        MvcResult result = mockMvc.perform(get("/api/v1/teams/{teamId}/charts/staff-candidates", teamA)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        List<Map<String, Object>> data = JsonPath.read(body(result), "$.data");
        assertThat(data).hasSize(1);
        assertThat(((Number) data.get(0).get("userId")).longValue()).isEqualTo(operator);
        assertThat(data.get(0).get("displayName")).isEqualTo("CHARTMX テスト");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 候補 API の認可（操作者の横断）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("候補 API はカルテ管理権限者（ADMIN・MANAGE_CHARTS を持つ DEPUTY_ADMIN）だけが 200")
    void candidates_allowedForChartManagers() throws Exception {
        Long deputyWith = createSubject(Role.DEPUTY_WITH_MANAGE_CHARTS, State.ACTIVE, "chartmx-op-deputy-with");
        em.flush();
        em.clear();
        for (Long caller : List.of(operator, deputyWith)) {
            setAuth(caller);
            MvcResult result = mockMvc.perform(candidatesRequest()).andReturn();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("候補 API は管理権限の無い在籍者・非所属・他テナント・SYSTEM_ADMIN には、カルテ一覧と同じ答え（200 以外）を返す")
    void candidates_deniedLikeListCharts() throws Exception {
        Map<String, Long> callers = new LinkedHashMap<>();
        callers.put("MANAGE_CHARTS の無い DEPUTY_ADMIN",
                createSubject(Role.DEPUTY_WITHOUT_MANAGE_CHARTS, State.ACTIVE, "chartmx-op-deputy-without"));
        callers.put("MEMBER", createSubject(Role.MEMBER, State.ACTIVE, "chartmx-op-member"));
        callers.put("SUPPORTER", createSubject(Role.SUPPORTER, State.ACTIVE, "chartmx-op-supporter"));
        callers.put("GUEST", createSubject(Role.GUEST, State.ACTIVE, "chartmx-op-guest"));
        callers.put("チーム B の ADMIN", createSubject(Role.TEAM_B_ADMIN, State.ACTIVE, "chartmx-op-team-b"));
        callers.put("組織だけの ADMIN", createSubject(Role.ORG_ONLY_ADMIN, State.ACTIVE, "chartmx-op-org"));
        callers.put("他テナント T の ADMIN", createSubject(Role.TENANT_T_ADMIN, State.ACTIVE, "chartmx-op-tenant"));
        callers.put("SYSTEM_ADMIN", createSubject(Role.SYSTEM_ADMIN, State.ACTIVE, "chartmx-op-sysadmin"));
        callers.put("脱退した元 ADMIN", createSubject(Role.ADMIN, State.LEFT, "chartmx-op-left-admin"));
        em.flush();
        em.clear();
        for (Map.Entry<String, Long> caller : callers.entrySet()) {
            setAuth(caller.getValue());
            MvcResult list = mockMvc.perform(get("/api/v1/teams/{teamId}/charts", teamA)).andReturn();
            MvcResult candidates = mockMvc.perform(candidatesRequest()).andReturn();
            assertThat(candidates.getResponse().getStatus()).as("%s: %s", caller.getKey(), body(candidates))
                    .isNotEqualTo(200)
                    .isEqualTo(list.getResponse().getStatus());
            assertThat(errorCode(candidates)).as(caller.getKey()).isEqualTo(errorCode(list));
            assertThat(body(candidates)).as(caller.getKey()).doesNotContain("\"data\"");
        }
    }

    @Test
    @DisplayName("CMP-261216-1048 AC1-6: 担当スタッフの権限だけの MEMBER・権限なしの DEPUTY_ADMIN・他チームの ADMIN は、カルテの候補・一覧・作成・更新・コピーが 403 で行が変わらない")
    void serveAsStaffDoesNotGrantChartManagement() throws Exception {
        Map<String, Long> callers = new LinkedHashMap<>();
        callers.put("SERVE_AS_STAFF だけを持つ MEMBER",
                createSubject(Role.MEMBER_WITH_STAFF_GROUP, State.ACTIVE, "chartmx-op-staff-member"));
        callers.put("権限なしの DEPUTY_ADMIN",
                createSubject(Role.DEPUTY_WITHOUT_MANAGE_CHARTS, State.ACTIVE, "chartmx-op-deputy-none"));
        callers.put("他チーム（B）の ADMIN", createSubject(Role.TEAM_B_ADMIN, State.ACTIVE, "chartmx-op-team-b-direct"));
        Long existing = persistChart(operator);
        em.flush();
        em.clear();
        for (Map.Entry<String, Long> caller : callers.entrySet()) {
            String label = caller.getKey();
            // 担当者に自分（候補になりうる人）を入れても、管理の権限は増えない
            Long self = caller.getValue();
            setAuth(self);
            long before = chartCount();
            List<MvcResult> results = List.of(
                    mockMvc.perform(candidatesRequest()).andReturn(),
                    mockMvc.perform(get("/api/v1/teams/{teamId}/charts", teamA)).andReturn(),
                    mockMvc.perform(create(self)).andReturn(),
                    mockMvc.perform(update(existing, self, true)).andReturn(),
                    mockMvc.perform(copy(existing, self)).andReturn());
            List<String> paths = List.of("候補", "一覧", "作成", "更新", "コピー");
            for (int i = 0; i < results.size(); i++) {
                assertThat(results.get(i).getResponse().getStatus()).as("%s %s: %s", label, paths.get(i),
                        body(results.get(i))).isEqualTo(403);
            }
            assertThat(chartCount()).as("%s: 行が増えない", label).isEqualTo(before);
            assertUnchanged(existing, operator, label + " 更新");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // セルの検査
    // ═════════════════════════════════════════════════════════════════════

    private void assertCell(String label, Long subject, boolean expected) throws Exception {
        em.flush();
        em.clear();
        setAuth(operator);
        Map<String, Boolean> passed = new LinkedHashMap<>();

        // 候補 API
        passed.put("候補 API", candidateIds().contains(subject));

        // 作成
        long before = chartCount();
        MvcResult created = mockMvc.perform(create(subject)).andReturn();
        passed.put("作成", created.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotInTeam(created, label + " 作成");
            assertThat(chartCount()).as("%s 作成: 行が増えない", label).isEqualTo(before);
        }

        // 更新（担当者を変更: operator → subject）
        Long changeChart = persistChart(operator);
        MvcResult changed = mockMvc.perform(update(changeChart, subject, true)).andReturn();
        passed.put("更新（変更）", changed.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotInTeam(changed, label + " 更新（変更）");
            assertUnchanged(changeChart, operator, label + " 更新（変更）");
        }

        // 更新（担当者を変えずに送る: subject → subject）
        Long unchangedChart = persistChart(subject);
        MvcResult unchanged = mockMvc.perform(update(unchangedChart, subject, true)).andReturn();
        passed.put("更新（不変更）", unchanged.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotInTeam(unchanged, label + " 更新（不変更）");
            assertUnchanged(unchangedChart, subject, label + " 更新（不変更）");
        }

        // 更新（null・省略）は担当者なしとして常に通る
        for (boolean send : List.of(true, false)) {
            Long clearChart = persistChart(subject);
            MvcResult cleared = mockMvc.perform(update(clearChart, null, send)).andReturn();
            assertThat(cleared.getResponse().getStatus()).as("%s 更新（%s）: %s", label, send ? "null" : "省略",
                    body(cleared)).isEqualTo(200);
            assertThat(staffOf(clearChart)).as("%s 更新（%s）", label, send ? "null" : "省略").isNull();
        }

        // コピー
        Long source = persistChart(operator);
        long beforeCopy = chartCount();
        MvcResult copied = mockMvc.perform(copy(source, subject)).andReturn();
        passed.put("コピー", copied.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotInTeam(copied, label + " コピー");
            assertThat(chartCount()).as("%s コピー: 行が増えない", label).isEqualTo(beforeCopy);
        }

        Map<String, Boolean> expectedMap = new LinkedHashMap<>();
        passed.keySet().forEach(k -> expectedMap.put(k, expected));
        assertThat(passed).as("%s: 候補 API ⇔ 作成・更新・コピー（期待 %s）", label, expected).isEqualTo(expectedMap);
    }

    private void assertUnchanged(Long chartId, Long staff, String label) {
        em.flush();
        em.clear();
        ChartRecordEntity after = chartRecordRepository.findById(chartId).orElseThrow();
        assertThat(after.getStaffUserId()).as("%s: 担当者が変わらない", label).isEqualTo(staff);
        assertThat(after.getChiefComplaint()).as("%s: 本文が変わらない", label).isEqualTo(CHIEF);
    }

    private void expectStaffNotInTeam(MvcResult result, String label) throws Exception {
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as("422 であること（%s）: %s", label, body).isEqualTo(422);
        assertThat(errorCode(result)).as(label).isEqualTo("CHART_022");
    }

    private Set<Long> candidateIds() throws Exception {
        MvcResult result = mockMvc.perform(candidatesRequest()).andReturn();
        assertThat(result.getResponse().getStatus()).as("候補 API: %s", body(result)).isEqualTo(200);
        List<Object> ids = JsonPath.read(body(result), "$.data[*].userId");
        Set<Long> set = new HashSet<>();
        ids.forEach(id -> set.add(((Number) id).longValue()));
        assertThat(set).as("候補に重複が無い").hasSize(ids.size());
        return set;
    }

    // ═════════════════════════════════════════════════════════════════════
    // 担当者候補（subject）の作成
    // ═════════════════════════════════════════════════════════════════════

    private Long createSubject(Role role, State state, String key) {
        Long id = insertUser(key + "-" + UUID.randomUUID().toString().substring(0, 6));
        ScopeType membershipScope = ScopeType.TEAM;
        Long membershipScopeId = teamA;
        switch (role) {
            case ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamA, null);
            }
            case DEPUTY_WITH_MANAGE_CHARTS -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", teamA, null);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, teamA, "MANAGE_CHARTS");
            }
            case DEPUTY_WITHOUT_MANAGE_CHARTS -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", teamA, null);
            }
            case MEMBER -> MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
            case SUPPORTER -> MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.SUPPORTER);
            case SUPPORTER_WITH_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.SUPPORTER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamA, null);
            }
            case ORG_ONLY_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgO, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", null, orgO);
                membershipScope = ScopeType.ORGANIZATION;
                membershipScopeId = orgO;
            }
            case SYSTEM_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            case SYSTEM_ADMIN_TEAM_MEMBER -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            }
            case GUEST -> MembershipTestHelper.insertUserRole(em, id, "GUEST", teamA, null);
            case ROLE_ONLY_ADMIN -> MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamA, null);
            case TEAM_B_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamB, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamB, null);
                membershipScopeId = teamB;
            }
            case TENANT_T_ADMIN -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamT, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "ADMIN", teamT, null);
                membershipScopeId = teamT;
            }
            case MEMBER_WITH_STAFF_GROUP -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "MEMBER", SERVE_AS_STAFF);
            }
            case MEMBER_WITH_TWO_STAFF_GROUPS -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "MEMBER", SERVE_AS_STAFF);
                MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "MEMBER", SERVE_AS_STAFF, "MANAGE_FILES");
            }
            case MEMBER_WITH_GROUP_WITHOUT_STAFF -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "MEMBER", "MANAGE_FILES");
            }
            case MEMBER_WITH_DEPUTY_TARGET_STAFF_GROUP -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "DEPUTY_ADMIN", SERVE_AS_STAFF);
            }
            case MEMBER_WITH_DELETED_STAFF_GROUP -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                Long groupId = MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "MEMBER", SERVE_AS_STAFF);
                em.createNativeQuery("UPDATE permission_groups SET deleted_at = NOW() WHERE id = :gid")
                        .setParameter("gid", groupId).executeUpdate();
            }
            case MEMBER_WITH_TEAM_B_STAFF_GROUP -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, teamB, null, "MEMBER", SERVE_AS_STAFF);
            }
            case MEMBER_WITH_ORG_STAFF_GROUP -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.assignPermissionGroup(em, id, null, orgO, "MEMBER", SERVE_AS_STAFF);
            }
            case SUPPORTER_WITH_STAFF_GROUP -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.SUPPORTER);
                MembershipTestHelper.assignPermissionGroup(em, id, teamA, null, "MEMBER", SERVE_AS_STAFF);
            }
            default -> throw new IllegalStateException(role.name());
        }
        switch (state) {
            case ACTIVE -> { }
            case LEFT -> em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                            + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                    .setParameter("uid", id).setParameter("st", membershipScope.name())
                    .setParameter("sid", membershipScopeId).executeUpdate();
            case ARCHIVED_MEMBERSHIP -> em.createNativeQuery("UPDATE memberships SET archived_at = UTC_TIMESTAMP(), "
                            + "archive_reason = 'RELOCATED', archive_expires_at = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) "
                            + "WHERE user_id = :uid AND scope_type = :st AND scope_id = :sid")
                    .setParameter("uid", id).setParameter("st", membershipScope.name())
                    .setParameter("sid", membershipScopeId).executeUpdate();
            case FROZEN -> updateUser(id, "UPDATE users SET status = 'FROZEN' WHERE id = :uid");
            // 退会猶予中: 退会の受付で users.deleted_at が入るが、memberships・user_roles は閉じない
            case WITHDRAWING -> updateUser(id, "UPDATE users SET deleted_at = NOW() WHERE id = :uid");
            // 論理削除（アーカイブ済みの利用者）
            case SOFT_DELETED -> updateUser(id, "UPDATE users SET status = 'ARCHIVED', deleted_at = NOW() WHERE id = :uid");
            default -> throw new IllegalStateException(state.name());
        }
        return id;
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエスト
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletRequestBuilder candidatesRequest() {
        return get("/api/v1/teams/{teamId}/charts/staff-candidates", teamA);
    }

    private MockHttpServletRequestBuilder create(Long staffUserId) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("customerUserId", customer);
        req.put("staffUserId", staffUserId);
        req.put("visitDate", LocalDate.now().toString());
        req.put("chiefComplaint", CHIEF);
        return json(post("/api/v1/teams/{teamId}/charts", teamA), req);
    }

    private MockHttpServletRequestBuilder update(Long chartId, Long staffUserId, boolean sendStaff) throws Exception {
        Map<String, Object> req = new HashMap<>();
        if (sendStaff) {
            req.put("staffUserId", staffUserId);
        }
        req.put("visitDate", LocalDate.now().toString());
        req.put("version", 0L);
        req.put("chiefComplaint", "CHARTMX 更新後");
        return json(put("/api/v1/teams/{teamId}/charts/{id}", teamA, chartId), req);
    }

    private MockHttpServletRequestBuilder copy(Long chartId, Long staffUserId) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("staffUserId", staffUserId);
        return json(post("/api/v1/teams/{teamId}/charts/{id}/copy", teamA, chartId), req);
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private static String errorCode(MvcResult result) throws Exception {
        String body = body(result);
        try {
            return JsonPath.read(body, "$.error.code");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private long chartCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM chart_records WHERE team_id = :tid")
                .setParameter("tid", teamA).getSingleResult()).longValue();
    }

    private Long staffOf(Long chartId) {
        em.flush();
        em.clear();
        return chartRecordRepository.findById(chartId).orElseThrow().getStaffUserId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Long persistChart(Long staffUserId) {
        Long id = chartRecordRepository.save(ChartRecordEntity.builder()
                .teamId(teamA)
                .customerUserId(customer)
                .staffUserId(staffUserId)
                .visitDate(LocalDate.now())
                .chiefComplaint(CHIEF)
                .allergyInfo("CHARTMX アレルギー")
                .isSharedToCustomer(false)
                .build()).getId();
        em.flush();
        return id;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void updateUser(Long userId, String sql) {
        em.createNativeQuery(sql).setParameter("uid", userId).executeUpdate();
    }

    private Long insertUser(String key) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'CHARTMX', 'テスト', 'CHARTMX テスト', 'ACTIVE', "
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
                                + "CONCAT('c-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private void linkTeamToOrganization(Long teamIdToLink, Long organizationId) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                                + "VALUES (:teamId, :orgId, 'ACTIVE', NOW(), NOW())")
                .setParameter("teamId", teamIdToLink)
                .setParameter("orgId", organizationId)
                .executeUpdate();
    }
}
