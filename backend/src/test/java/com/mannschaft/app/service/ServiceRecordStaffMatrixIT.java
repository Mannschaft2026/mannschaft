package com.mannschaft.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-1048: 施術記録（サービス記録）の担当者に「担当者になれない人」がどの経路でも入らないことの総当たり検証
 * （実 MySQL + 実 Spring MVC）。
 *
 * <p>担当者になれる人はカルテと同じ（マスター裁定 2026-12-16）。判定の正本は
 * {@code ScopeContentAccessGate#isActiveTeamStaff}（一括は {@code TeamRecipientAccessQuery#findActiveTeamStaff}）で、
 * 型はカルテの {@code ChartStaffMatrixIT} に揃える。</p>
 *
 * <p>舞台: チーム A（検証対象）・チーム B（A と同じ組織 O に加盟）、組織 O、他テナント T（別組織とそのチーム）。
 * 役割 × 状態のセルごとに担当者候補（subject）を 1 人作り、経路（作成・一括作成〔ALL_OR_NOTHING・BEST_EFFORT〕・
 * 更新〔変更／不変更／null／省略〕・複製〔指定あり・省略〕）を通す。期待は全セルで
 * 「作成・一括作成・更新（変更・不変更）・複製が通る ⇔ 役割が A の ADMIN / DEPUTY_ADMIN かつ状態が在籍」。
 * 不適格は 422 SERVICE_RECORD_023 で行が変わらない（作成・複製は行が増えず、更新は担当者も本文も変わらない）。
 * 一括作成の BEST_EFFORT では不適格の行だけが FAILED になり、適格の行は作られる。null・省略は担当者なしとして常に通る。</p>
 *
 * <p>担当スタッフの権限（SERVE_AS_STAFF）をチームの MEMBER 向け権限グループで持つ在籍中の MEMBER も担当者になれる。
 * 権限まわりの役割（真 1・偽 7）を総当たりに加える。権限カタログは {@code ddl-auto=create} で空なので、権限の行はテストで投入する。
 * 担当スタッフの権限だけを持つ MEMBER は施術記録を管理できない（管理の経路は 403）ので、複製（省略）のセルは数えず、
 * 管理の経路の 403 は別のテストで確かめる。</p>
 *
 * <p>複製で担当者を省いたときは操作者が担当者になる（設計書 F07.1）。この自動で入る値も同じく検証し、
 * 操作者が担当者になれない人なら 422 SERVICE_RECORD_023 にする。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1048 施術記録担当者の総当たり（役割 × 状態 × 経路）")
class ServiceRecordStaffMatrixIT extends AbstractMySqlIntegrationTest {

    private static final Long MISSING_USER_ID = 999_999_999L;
    private static final String TITLE = "SVCSTAFF 施術";
    private static final String STAFF_NOT_IN_TEAM = "SERVICE_RECORD_023";
    private static final String SERVE_AS_STAFF = "SERVE_AS_STAFF";

    /** 担当者候補の役割。 */
    enum Role {
        /** チーム A に MEMBER 種別で在籍する ADMIN */
        ADMIN(true, true),
        /** チーム A の DEPUTY_ADMIN（MANAGE_SERVICE_RECORDS あり） */
        DEPUTY_WITH_PERMISSION(true, true),
        /** チーム A の DEPUTY_ADMIN（permission なし。担当者にはなれる） */
        DEPUTY_WITHOUT_PERMISSION(true, true),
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
        /** チーム A の MEMBER＋A の MEMBER 向けグループ（SERVE_AS_STAFF を含む。担当者になれるが管理はできない） */
        MEMBER_WITH_STAFF_GROUP(true, true),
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

        /** 施術記録の管理の門を通らない（複製（省略）で操作者になれない）担当者になれる役割。 */
        boolean staffWithoutManagement() {
            return this == MEMBER_WITH_STAFF_GROUP;
        }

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
    @Autowired private ServiceRecordRepository serviceRecordRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @PersistenceContext private EntityManager em;

    private TeamOrgFixtureHelper.CommittedTeam committedTeamA;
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
        committedTeamA = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "SVCSTAFF A " + suffix);
        teamA = committedTeamA.id();
        teamB = insertTeam("SVCSTAFF B " + suffix);
        orgO = insertOrganization("SVCSTAFF O " + suffix);
        linkTeamToOrganization(teamA, orgO);
        linkTeamToOrganization(teamB, orgO);
        orgT = insertOrganization("SVCSTAFF T " + suffix);
        teamT = insertTeam("SVCSTAFF T-team " + suffix);
        linkTeamToOrganization(teamT, orgT);

        operator = insertUser("svcstaff-operator");
        MembershipTestHelper.insertMembership(em, operator, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, operator, "ADMIN", teamA, null);

        customer = insertUser("svcstaff-customer");
        MembershipTestHelper.insertMembership(em, customer, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (committedTeamA != null) {
            committedTeamA.rollbackAndDelete(transactionManager, em);
        }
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
    @DisplayName("作成・一括作成・更新・複製が通る ⇔ 担当者になれる（不適格は 422 SERVICE_RECORD_023 で行が不変）")
    void matrix(Role role, State state) throws Exception {
        Long subject = createSubject(role, state,
                "svcstaff-" + role.name().toLowerCase() + "-" + state.name().toLowerCase());
        boolean expected = role.eligibleRole && state == State.ACTIVE;
        assertCell(role + " × " + state, subject, expected, !role.staffWithoutManagement());
    }

    @Test
    @DisplayName("物理削除（存在しない利用者 ID）は作成・一括作成・更新・複製とも 422 SERVICE_RECORD_023")
    void matrix_missingUser() throws Exception {
        assertCell("存在しない利用者 ID", MISSING_USER_ID, false, false);
    }

    @Test
    @DisplayName("複製で担当者を省くと、担当者になれる操作者（ADMIN）が担当者に入る")
    void duplicate_omitted_eligibleOperatorBecomesStaff() throws Exception {
        Long source = persistRecord(operator);
        setAuth(operator);
        for (boolean sendNull : List.of(false, true)) {
            MvcResult result = mockMvc.perform(duplicate(source, null, sendNull)).andReturn();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
            Long newId = ((Number) JsonPath.read(body(result), "$.data.id")).longValue();
            assertThat(staffOf(newId)).isEqualTo(operator);
        }
    }

    @Test
    @DisplayName("複製で担当者を省くと、管理者の門は通るが担当者になれない操作者は 422 SERVICE_RECORD_023 で行が増えない")
    void duplicate_omitted_ineligibleOperatorIsRejected() throws Exception {
        // 公開チームでは、在籍の無い ADMIN ロールだけの人・SUPPORTER 種別の ADMIN も管理者の門を通る
        //（チームロールの無い SYSTEM_ADMIN は門で 403 COMMON_002 になり、担当者の検証まで届かない。総当たり側で確かめる）
        Map<String, Long> operators = new LinkedHashMap<>();
        operators.put("SUPPORTER 種別の ADMIN", createSubject(Role.SUPPORTER_WITH_ADMIN, State.ACTIVE, "svcstaff-dup-sup"));
        operators.put("ロールだけの ADMIN", createSubject(Role.ROLE_ONLY_ADMIN, State.ACTIVE, "svcstaff-dup-role"));
        Long source = persistRecord(operator);
        em.flush();
        em.clear();
        for (Map.Entry<String, Long> op : operators.entrySet()) {
            setAuth(op.getValue());
            long before = recordCount();
            MvcResult result = mockMvc.perform(duplicate(source, null, false)).andReturn();
            expectStaffNotInTeam(result, op.getKey() + " 複製（省略）");
            assertThat(recordCount()).as("%s: 行が増えない", op.getKey()).isEqualTo(before);
        }
    }

    @Test
    @DisplayName("一括作成 BEST_EFFORT: 正常な行と null の行を混ぜると、正常な行は作られ null の行だけ FAILED（担当者の事前集計で 500 にしない）")
    void bulk_bestEffort_nullElement_onlyThatRowFails() throws Exception {
        setAuth(operator);
        long before = recordCount();
        MvcResult result = mockMvc.perform(bulkWithNullElement("BEST_EFFORT")).andReturn();
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(207);
        assertThat((String) JsonPath.read(body, "$.data.results[0].status")).isEqualTo("SUCCESS");
        assertThat((String) JsonPath.read(body, "$.data.results[1].status")).isEqualTo("FAILED");
        assertThat((String) JsonPath.read(body, "$.data.results[2].status")).isEqualTo("SUCCESS");
        assertThat(recordCount()).as("正常な 2 行だけ増える").isEqualTo(before + 2);
        TransactionStatus status = transactionManager.getTransaction(new DefaultTransactionDefinition());
        assertThat(status.isRollbackOnly()).as("BEST_EFFORT はロールバック指定にならない（正常な行は確定する）").isFalse();
        transactionManager.commit(status);
    }

    @Test
    @DisplayName("一括作成 ALL_OR_NOTHING: null の行が混ざると従来どおり 500 で、トランザクションはロールバック（1 行も残らない）")
    void bulk_allOrNothing_nullElement_unchangedBehavior() throws Exception {
        setAuth(operator);
        MvcResult result = mockMvc.perform(bulkWithNullElement("ALL_OR_NOTHING")).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(500);
        // 従来（修正前の main）どおり、前の行を保存した後に null の行で失敗し、bulkCreate のトランザクションごと
        // ロールバックされる。本テストはテストのトランザクションに参加しているので行数ではなく、ロールバック指定で確かめる。
        TransactionStatus status = transactionManager.getTransaction(new DefaultTransactionDefinition());
        assertThat(status.isRollbackOnly()).as("一括作成のトランザクションがロールバック指定になる").isTrue();
        transactionManager.rollback(status);
    }

    @Test
    @DisplayName("CMP-261216-1048 AC1-6: 担当スタッフの権限だけを持つ MEMBER は、施術記録の作成・一括作成・更新・複製が 403 で行が変わらない（担当者にはなれる）")
    void serveAsStaffMemberCannotManageServiceRecords() throws Exception {
        Long staffMember = createSubject(Role.MEMBER_WITH_STAFF_GROUP, State.ACTIVE, "svcstaff-op-staff-member");
        Long source = persistRecord(operator);
        em.flush();
        em.clear();
        setAuth(staffMember);
        long before = recordCount();
        List<MvcResult> results = List.of(
                mockMvc.perform(create(staffMember)).andReturn(),
                mockMvc.perform(bulk("ALL_OR_NOTHING", staffMember, staffMember)).andReturn(),
                mockMvc.perform(update(source, staffMember, true)).andReturn(),
                mockMvc.perform(duplicate(source, staffMember, true)).andReturn(),
                mockMvc.perform(duplicate(source, null, false)).andReturn());
        List<String> paths = List.of("作成", "一括作成", "更新", "複製（指定あり）", "複製（省略）");
        for (int i = 0; i < results.size(); i++) {
            assertThat(results.get(i).getResponse().getStatus()).as("%s: %s", paths.get(i), body(results.get(i)))
                    .isEqualTo(403);
        }
        assertThat(recordCount()).as("行が増えない").isEqualTo(before);
        assertUnchanged(source, operator, "更新");
    }

    private MockHttpServletRequestBuilder bulkWithNullElement(String mode) throws Exception {
        List<Map<String, Object>> records = new ArrayList<>();
        records.add(recordBody(operator));
        records.add(null);
        records.add(recordBody(null));
        Map<String, Object> req = new HashMap<>();
        req.put("mode", mode);
        req.put("records", records);
        return json(post("/api/v1/teams/{teamId}/service-records/bulk", teamA), req);
    }

    // ═════════════════════════════════════════════════════════════════════
    // セルの検査
    // ═════════════════════════════════════════════════════════════════════

    private void assertCell(String label, Long subject, boolean expected, boolean subjectCanLogin)
            throws Exception {
        em.flush();
        em.clear();
        setAuth(operator);
        Map<String, Boolean> passed = new LinkedHashMap<>();

        // 作成
        long before = recordCount();
        MvcResult created = mockMvc.perform(create(subject)).andReturn();
        passed.put("作成", created.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotInTeam(created, label + " 作成");
            assertThat(recordCount()).as("%s 作成: 行が増えない", label).isEqualTo(before);
        }

        // 一括作成（ALL_OR_NOTHING: 適格の operator 行と subject 行）
        long beforeAll = recordCount();
        MvcResult allOrNothing = mockMvc.perform(bulk("ALL_OR_NOTHING", operator, subject)).andReturn();
        passed.put("一括作成（ALL_OR_NOTHING）", allOrNothing.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotInTeam(allOrNothing, label + " 一括作成（ALL_OR_NOTHING）");
            assertThat(recordCount()).as("%s 一括作成（ALL_OR_NOTHING）: 1 行も増えない", label).isEqualTo(beforeAll);
        }

        // 一括作成（BEST_EFFORT: 不適格の行だけ FAILED、適格の operator 行は作られる）
        long beforeBest = recordCount();
        MvcResult bestEffort = mockMvc.perform(bulk("BEST_EFFORT", operator, subject)).andReturn();
        String bestBody = body(bestEffort);
        boolean subjectRowSucceeded = bestEffort.getResponse().getStatus() == 201
                && "SUCCESS".equals(JsonPath.read(bestBody, "$.data.results[1].status"));
        passed.put("一括作成（BEST_EFFORT）", subjectRowSucceeded);
        if (!expected) {
            assertThat(bestEffort.getResponse().getStatus()).as("%s 一括作成（BEST_EFFORT）: %s", label, bestBody)
                    .isEqualTo(207);
            assertThat((String) JsonPath.read(bestBody, "$.data.results[0].status")).isEqualTo("SUCCESS");
            assertThat((String) JsonPath.read(bestBody, "$.data.results[1].status")).isEqualTo("FAILED");
            assertThat((String) JsonPath.read(bestBody, "$.data.results[1].error")).as(label).contains("担当者");
            assertThat(recordCount()).as("%s 一括作成（BEST_EFFORT）: 適格の 1 行だけ増える", label)
                    .isEqualTo(beforeBest + 1);
        }

        // 更新（担当者を変更: operator → subject）
        Long changeRecord = persistRecord(operator);
        MvcResult changed = mockMvc.perform(update(changeRecord, subject, true)).andReturn();
        passed.put("更新（変更）", changed.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotInTeam(changed, label + " 更新（変更）");
            assertUnchanged(changeRecord, operator, label + " 更新（変更）");
        }

        // 更新（担当者を変えずに送る: subject → subject）
        Long unchangedRecord = persistRecord(subject);
        MvcResult unchanged = mockMvc.perform(update(unchangedRecord, subject, true)).andReturn();
        passed.put("更新（不変更）", unchanged.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotInTeam(unchanged, label + " 更新（不変更）");
            assertUnchanged(unchangedRecord, subject, label + " 更新（不変更）");
        }

        // 更新（null・省略）は担当者なしとして常に通る
        for (boolean send : List.of(true, false)) {
            Long clearRecord = persistRecord(subject);
            MvcResult cleared = mockMvc.perform(update(clearRecord, null, send)).andReturn();
            assertThat(cleared.getResponse().getStatus()).as("%s 更新（%s）: %s", label, send ? "null" : "省略",
                    body(cleared)).isEqualTo(200);
            assertThat(staffOf(clearRecord)).as("%s 更新（%s）", label, send ? "null" : "省略").isNull();
        }

        // 作成（null・省略）も担当者なしとして常に通る
        MvcResult createdWithoutStaff = mockMvc.perform(create(null)).andReturn();
        assertThat(createdWithoutStaff.getResponse().getStatus()).as("%s 作成（null）: %s", label,
                body(createdWithoutStaff)).isEqualTo(201);

        // 複製（指定あり）
        Long source = persistRecord(operator);
        long beforeDup = recordCount();
        MvcResult duplicated = mockMvc.perform(duplicate(source, subject, true)).andReturn();
        passed.put("複製（指定あり）", duplicated.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotInTeam(duplicated, label + " 複製（指定あり）");
            assertThat(recordCount()).as("%s 複製（指定あり）: 行が増えない", label).isEqualTo(beforeDup);
        }

        // 複製（省略）: 操作者（subject 本人）が担当者に入る。管理者の門を通らない人は 403、通るが担当者になれない人は 422
        if (subjectCanLogin) {
            setAuth(subject);
            long beforeOmit = recordCount();
            MvcResult omitted = mockMvc.perform(duplicate(source, null, false)).andReturn();
            int status = omitted.getResponse().getStatus();
            passed.put("複製（省略）", status == 201);
            if (expected && status == 201) {
                Long newId = ((Number) JsonPath.read(body(omitted), "$.data.id")).longValue();
                assertThat(staffOf(newId)).as("%s 複製（省略）: 操作者が担当者", label).isEqualTo(subject);
            }
            if (!expected) {
                assertThat(status).as("%s 複製（省略）: %s", label, body(omitted)).isIn(403, 422);
                if (status == 422) {
                    assertThat(errorCode(omitted)).as(label).isEqualTo(STAFF_NOT_IN_TEAM);
                }
                assertThat(recordCount()).as("%s 複製（省略）: 行が増えない", label).isEqualTo(beforeOmit);
            }
            setAuth(operator);
        }

        Map<String, Boolean> expectedMap = new LinkedHashMap<>();
        passed.keySet().forEach(k -> expectedMap.put(k, expected));
        assertThat(passed).as("%s: 作成・一括作成・更新・複製（期待 %s）", label, expected).isEqualTo(expectedMap);
    }

    private void assertUnchanged(Long recordId, Long staff, String label) {
        em.flush();
        em.clear();
        ServiceRecordEntity after = serviceRecordRepository.findById(recordId).orElseThrow();
        assertThat(after.getStaffUserId()).as("%s: 担当者が変わらない", label).isEqualTo(staff);
        assertThat(after.getTitle()).as("%s: 本文が変わらない", label).isEqualTo(TITLE);
    }

    private void expectStaffNotInTeam(MvcResult result, String label) throws Exception {
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as("422 であること（%s）: %s", label, body).isEqualTo(422);
        assertThat(errorCode(result)).as(label).isEqualTo(STAFF_NOT_IN_TEAM);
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
            case DEPUTY_WITH_PERMISSION -> {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN", teamA, null);
                MembershipTestHelper.grantTeamDeputyPermission(em, id, teamA, "MANAGE_SERVICE_RECORDS");
            }
            case DEPUTY_WITHOUT_PERMISSION -> {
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

    private Map<String, Object> recordBody(Long staffUserId) {
        Map<String, Object> req = new HashMap<>();
        req.put("memberUserId", customer);
        req.put("staffUserId", staffUserId);
        req.put("serviceDate", LocalDate.now().toString());
        req.put("title", TITLE);
        return req;
    }

    private MockHttpServletRequestBuilder create(Long staffUserId) throws Exception {
        return json(post("/api/v1/teams/{teamId}/service-records", teamA), recordBody(staffUserId));
    }

    private MockHttpServletRequestBuilder bulk(String mode, Long... staffUserIds) throws Exception {
        List<Map<String, Object>> records = new ArrayList<>();
        for (Long staff : staffUserIds) {
            records.add(recordBody(staff));
        }
        Map<String, Object> req = new HashMap<>();
        req.put("mode", mode);
        req.put("records", records);
        return json(post("/api/v1/teams/{teamId}/service-records/bulk", teamA), req);
    }

    private MockHttpServletRequestBuilder update(Long recordId, Long staffUserId, boolean sendStaff) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("memberUserId", customer);
        if (sendStaff) {
            req.put("staffUserId", staffUserId);
        }
        req.put("serviceDate", LocalDate.now().toString());
        req.put("title", "SVCSTAFF 更新後");
        return json(put("/api/v1/teams/{teamId}/service-records/{id}", teamA, recordId), req);
    }

    private MockHttpServletRequestBuilder duplicate(Long recordId, Long staffUserId, boolean sendStaff)
            throws Exception {
        Map<String, Object> req = new HashMap<>();
        if (sendStaff) {
            req.put("staffUserId", staffUserId);
        }
        return json(post("/api/v1/teams/{teamId}/service-records/{id}/duplicate", teamA, recordId), req);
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

    private long recordCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM service_records WHERE team_id = :tid")
                .setParameter("tid", teamA).getSingleResult()).longValue();
    }

    private Long staffOf(Long recordId) {
        em.flush();
        em.clear();
        return serviceRecordRepository.findById(recordId).orElseThrow().getStaffUserId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Long persistRecord(Long staffUserId) {
        Long id = serviceRecordRepository.save(ServiceRecordEntity.builder()
                .teamId(teamA)
                .memberUserId(customer)
                .staffUserId(staffUserId)
                .serviceDate(LocalDate.now())
                .title(TITLE)
                .status(ServiceRecordStatus.DRAFT)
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
                                + "VALUES (:email, :emailLookup, 'SVCSTAFF', 'テスト', 'SVCSTAFF テスト', 'ACTIVE', "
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
