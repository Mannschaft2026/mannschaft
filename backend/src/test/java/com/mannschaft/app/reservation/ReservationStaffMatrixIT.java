package com.mannschaft.app.reservation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import com.mannschaft.app.reservation.repository.ReservationSlotTemplateRepository;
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
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-1048 PR-2: 予約枠・週間テンプレート・予約ラインの担当スタッフに「担当者になれない人」を入れられないことの
 * 総当たり検証（実 MySQL + 実 Spring MVC）。
 *
 * <p>担当者になれる人はカルテ・施術記録と同じ（判定の正本は {@code ScopeContentAccessGate#isActiveTeamStaff}、
 * 一括は {@code TeamRecipientAccessQuery#findActiveTeamStaff}）。型は {@code ChartStaffMatrixIT}・
 * {@code ServiceRecordStaffMatrixIT} に揃える。</p>
 *
 * <ul>
 *   <li>AC2-1: 役割 × 状態 × 経路（枠・テンプレ・ラインの作成と更新〔変更・不変更〕）。保存が通る ⇔ 担当者になれる。
 *       不適格・存在しない利用者は 422 RESERVATION_057 で、行は変わらない。</li>
 *   <li>AC2-2: null・省略は検証しない（作成は担当なし、更新は据え置き）。</li>
 *   <li>AC2-3: 判定の順（404 → 既存の入力検証 → 057 → テンプレの重複 007）と境界値。</li>
 *   <li>AC2-5: 操作者の認可（担当スタッフの権限だけの MEMBER・他チームの ADMIN・MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN は
 *       403、行は変わらない。権限を持つ DEPUTY_ADMIN は通る。CMP-261225-0240）。</li>
 *   <li>AC2-6: テンプレの clearStaffUserId（clear が勝つ）。重複で失敗したときのロールバックは
 *       {@code ReservationTemplateStaffClearRollbackIT}（トランザクションを実際に確定させる別クラス）で確かめる。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1048 PR-2 予約の担当スタッフの総当たり（役割 × 状態 × 経路）")
class ReservationStaffMatrixIT extends AbstractMySqlIntegrationTest {

    private static final Long MISSING_USER_ID = 999_999_999L;
    private static final String STAFF_NOT_ASSIGNABLE = "RESERVATION_057";
    private static final String SERVE_AS_STAFF = "SERVE_AS_STAFF";
    private static final String TITLE = "RSVSTAFF 元";
    private static final String NEW_TITLE = "RSVSTAFF 更新後";
    private static final LocalTime START = LocalTime.of(10, 0);
    private static final LocalTime END = LocalTime.of(11, 0);

    /** 担当者候補の役割（施術記録・カルテの総当たりと同じ集合）。 */
    enum Role {
        ADMIN(true, true),
        DEPUTY_WITH_PERMISSION(true, true),
        DEPUTY_WITHOUT_PERMISSION(true, true),
        MEMBER(true, false),
        SUPPORTER(true, false),
        SUPPORTER_WITH_ADMIN(true, false),
        ORG_ONLY_ADMIN(true, false),
        SYSTEM_ADMIN(false, false),
        SYSTEM_ADMIN_TEAM_MEMBER(true, false),
        GUEST(false, false),
        ROLE_ONLY_ADMIN(false, false),
        TEAM_B_ADMIN(true, false),
        TENANT_T_ADMIN(true, false),
        MEMBER_WITH_STAFF_GROUP(true, true),
        MEMBER_WITH_GROUP_WITHOUT_STAFF(true, false),
        MEMBER_WITH_DEPUTY_TARGET_STAFF_GROUP(true, false),
        MEMBER_WITH_DELETED_STAFF_GROUP(true, false),
        MEMBER_WITH_TEAM_B_STAFF_GROUP(true, false),
        MEMBER_WITH_ORG_STAFF_GROUP(true, false),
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
    @Autowired private ReservationSlotTemplateRepository templateRepository;

    @PersistenceContext private EntityManager em;

    private Long teamA;
    private Long teamB;
    private Long orgO;
    private Long orgT;
    private Long teamT;
    private Long operator;
    private Long teamBAdmin;
    private LocalDate slotDate;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        teamA = insertTeam("RSVSTAFF A " + suffix);
        teamB = insertTeam("RSVSTAFF B " + suffix);
        orgO = insertOrganization("RSVSTAFF O " + suffix);
        linkTeamToOrganization(teamA, orgO);
        linkTeamToOrganization(teamB, orgO);
        orgT = insertOrganization("RSVSTAFF T " + suffix);
        teamT = insertTeam("RSVSTAFF T-team " + suffix);
        linkTeamToOrganization(teamT, orgT);

        operator = insertUser("rsvstaff-operator");
        MembershipTestHelper.insertMembership(em, operator, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, operator, "ADMIN", teamA, null);

        teamBAdmin = insertUser("rsvstaff-teamb-admin");
        MembershipTestHelper.insertMembership(em, teamBAdmin, ScopeType.TEAM, teamB, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamBAdmin, "ADMIN", teamB, null);

        slotDate = LocalDate.now().plusDays(7);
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
    // AC2-1 / AC2-2: 総当たり
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("cells")
    @DisplayName("AC2-1: 枠・テンプレ・ラインの作成と更新が通る ⇔ 担当者になれる（不適格は 422 RESERVATION_057 で行が不変）")
    void matrix(Role role, State state) throws Exception {
        Long subject = createSubject(role, state,
                "rsvstaff-" + role.name().toLowerCase() + "-" + state.name().toLowerCase());
        boolean expected = role.eligibleRole && state == State.ACTIVE;
        assertCell(role + " × " + state, subject, expected);
    }

    @Test
    @DisplayName("AC2-1: 物理削除（存在しない利用者 ID）は 6 経路とも 422 RESERVATION_057")
    void matrix_missingUser() throws Exception {
        assertCell("存在しない利用者 ID", MISSING_USER_ID, false);
    }

    private void assertCell(String label, Long subject, boolean expected) throws Exception {
        em.flush();
        em.clear();
        setAuth(operator);
        Map<String, Boolean> passed = new LinkedHashMap<>();

        // ── 枠 ──
        long beforeSlots = count("reservation_slots");
        MvcResult slotCreated = mockMvc.perform(createSlot(subject)).andReturn();
        passed.put("枠の作成", slotCreated.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotAssignable(slotCreated, label + " 枠の作成");
            assertThat(count("reservation_slots")).as("%s 枠の作成: 行が増えない", label).isEqualTo(beforeSlots);
        }

        Long changeSlot = slotFixture(operator);
        MvcResult slotChanged = mockMvc.perform(patchSlot(changeSlot, staffAndTitle(subject))).andReturn();
        passed.put("枠の更新（変更）", slotChanged.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotAssignable(slotChanged, label + " 枠の更新（変更）");
            assertSlot(changeSlot, operator, TITLE, label + " 枠の更新（変更）");
        }

        Long sameSlot = slotFixture(subject);
        MvcResult slotSame = mockMvc.perform(patchSlot(sameSlot, staffAndTitle(subject))).andReturn();
        passed.put("枠の更新（不変更）", slotSame.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotAssignable(slotSame, label + " 枠の更新（不変更）");
            assertSlot(sameSlot, subject, TITLE, label + " 枠の更新（不変更）");
        }

        // ── テンプレ ──
        long beforeTemplates = count("reservation_slot_templates");
        MvcResult templateCreated = mockMvc.perform(createTemplate(subject)).andReturn();
        passed.put("テンプレの作成", templateCreated.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotAssignable(templateCreated, label + " テンプレの作成");
            assertThat(count("reservation_slot_templates")).as("%s テンプレの作成: 行が増えない", label)
                    .isEqualTo(beforeTemplates);
        }

        UUID changeTemplate = templateFixture(operator);
        MvcResult templateChanged = mockMvc.perform(patchTemplate(changeTemplate, staffAndTitle(subject))).andReturn();
        passed.put("テンプレの更新（変更）", templateChanged.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotAssignable(templateChanged, label + " テンプレの更新（変更）");
            assertTemplate(changeTemplate, operator, TITLE, label + " テンプレの更新（変更）");
        }

        UUID sameTemplate = templateFixture(subject);
        MvcResult templateSame = mockMvc.perform(patchTemplate(sameTemplate, staffAndTitle(subject))).andReturn();
        passed.put("テンプレの更新（不変更）", templateSame.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotAssignable(templateSame, label + " テンプレの更新（不変更）");
            assertTemplate(sameTemplate, subject, TITLE, label + " テンプレの更新（不変更）");
        }

        // ── ライン ──
        long beforeLines = count("reservation_lines");
        MvcResult lineCreated = mockMvc.perform(createLine(subject, 1)).andReturn();
        passed.put("ラインの作成", lineCreated.getResponse().getStatus() == 201);
        if (!expected) {
            expectStaffNotAssignable(lineCreated, label + " ラインの作成");
            assertThat(count("reservation_lines")).as("%s ラインの作成: 行が増えない", label).isEqualTo(beforeLines);
        }

        Long changeLine = lineFixture(operator);
        MvcResult lineChanged = mockMvc.perform(patchLine(changeLine, lineStaffAndName(subject))).andReturn();
        passed.put("ラインの更新（変更）", lineChanged.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotAssignable(lineChanged, label + " ラインの更新（変更）");
            assertLine(changeLine, operator, TITLE, label + " ラインの更新（変更）");
        }

        Long sameLine = lineFixture(subject);
        MvcResult lineSame = mockMvc.perform(patchLine(sameLine, lineStaffAndName(subject))).andReturn();
        passed.put("ラインの更新（不変更）", lineSame.getResponse().getStatus() == 200);
        if (!expected) {
            expectStaffNotAssignable(lineSame, label + " ラインの更新（不変更）");
            assertLine(sameLine, subject, TITLE, label + " ラインの更新（不変更）");
        }

        Map<String, Boolean> expectedMap = new LinkedHashMap<>();
        passed.keySet().forEach(k -> expectedMap.put(k, expected));
        assertThat(passed).as("%s: 6 経路（期待 %s）", label, expected).isEqualTo(expectedMap);

        // ── AC2-2: null・省略は検証しない（担当者になれない人が残った行でも、担当を送らない更新は据え置きで通る）──
        for (boolean sendNull : List.of(true, false)) {
            String how = sendNull ? "null" : "省略";
            Map<String, Object> slotBody = titleOnly(NEW_TITLE);
            Map<String, Object> templateBody = titleOnly(NEW_TITLE);
            Map<String, Object> lineBody = new HashMap<>(Map.of("name", NEW_TITLE));
            if (sendNull) {
                slotBody.put("staffUserId", null);
                templateBody.put("staffUserId", null);
                lineBody.put("defaultStaffUserId", null);
            }
            Long keepSlot = slotFixture(subject);
            expectStatus(mockMvc.perform(patchSlot(keepSlot, slotBody)).andReturn(), 200, label + " 枠の更新（" + how + "）");
            assertSlot(keepSlot, subject, NEW_TITLE, label + " 枠の更新（" + how + "）: 据え置き");
            UUID keepTemplate = templateFixture(subject);
            expectStatus(mockMvc.perform(patchTemplate(keepTemplate, templateBody)).andReturn(), 200,
                    label + " テンプレの更新（" + how + "）");
            assertTemplate(keepTemplate, subject, NEW_TITLE, label + " テンプレの更新（" + how + "）: 据え置き");
            Long keepLine = lineFixture(subject);
            expectStatus(mockMvc.perform(patchLine(keepLine, lineBody)).andReturn(), 200,
                    label + " ラインの更新（" + how + "）");
            assertLine(keepLine, subject, NEW_TITLE, label + " ラインの更新（" + how + "）: 据え置き");
        }
    }

    @Test
    @DisplayName("AC2-2: 作成で担当を null・省略にすると担当なしで通る（枠・テンプレ・ライン）")
    void create_withoutStaff_passes() throws Exception {
        setAuth(operator);
        expectStatus(mockMvc.perform(createSlot(null)).andReturn(), 201, "枠の作成（null）");
        expectStatus(mockMvc.perform(createTemplate(null)).andReturn(), 201, "テンプレの作成（null）");
        expectStatus(mockMvc.perform(createLine(null, 1)).andReturn(), 201, "ラインの作成（null）");
        Map<String, Object> slot = slotBody(null);
        slot.remove("staffUserId");
        expectStatus(mockMvc.perform(json(post("/api/v1/teams/{teamId}/reservation-slots", teamA), slot)).andReturn(),
                201, "枠の作成（省略）");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2-3: 判定の順と境界値
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2-3 テンプレの作成: 上限 037 → 時刻 007/022 → ライン 001 → 担当 057 → 重複 007")
    void order_templateCreate() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-tc");
        Long otherLine = lineOfTeam(teamB);
        Long ownLine = lineOfTeam(teamA);
        templateRepository.save(template(ownLine, START, END, null));
        em.flush();
        em.clear();
        setAuth(operator);

        expectError(mockMvc.perform(createTemplate(bad, LocalTime.of(11, 0), LocalTime.of(10, 0), null)).andReturn(),
                400, "RESERVATION_007", "時刻の逆転（担当が不正でも先）");
        expectError(mockMvc.perform(createTemplate(bad, LocalTime.of(10, 0), LocalTime.of(10, 0), null)).andReturn(),
                400, "RESERVATION_007", "同時刻（担当が不正でも先）");
        expectError(mockMvc.perform(createTemplate(bad, LocalTime.of(10, 0), LocalTime.of(10, 15), null)).andReturn(),
                400, "RESERVATION_022", "30 分グリッド違反・30 分未満（担当が不正でも先）");
        expectError(mockMvc.perform(createTemplate(bad, START, END, otherLine)).andReturn(),
                404, "RESERVATION_001", "他チームのライン（担当が不正でも 001）");
        expectError(mockMvc.perform(createTemplate(bad, LocalTime.of(10, 30), LocalTime.of(11, 30), ownLine)).andReturn(),
                422, STAFF_NOT_ASSIGNABLE, "担当が不正で重複もある（057 が先）");
        expectError(mockMvc.perform(createTemplate(bad, LocalTime.of(14, 0), LocalTime.of(15, 0), ownLine)).andReturn(),
                422, STAFF_NOT_ASSIGNABLE, "担当だけが不正");
        expectError(mockMvc.perform(createTemplate(operator, LocalTime.of(10, 30), LocalTime.of(11, 30), ownLine))
                .andReturn(), 400, "RESERVATION_007", "担当が正しく重複");
    }

    @Test
    @DisplayName("AC2-3 テンプレの作成: 499 件なら通り、500 件なら担当が不正でも上限 037")
    void order_templateCreate_limit() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-limit");
        List<ReservationSlotTemplateEntity> many = new ArrayList<>();
        for (int i = 0; i < 499; i++) {
            many.add(template(null, START, END, null));
        }
        templateRepository.saveAll(many);
        em.flush();
        em.clear();
        setAuth(operator);

        expectStatus(mockMvc.perform(createTemplate(operator)).andReturn(), 201, "499 件 → 500 件目は通る");
        expectError(mockMvc.perform(createTemplate(bad)).andReturn(), 400, "RESERVATION_037", "500 件（担当が不正でも 037）");
        expectError(mockMvc.perform(createTemplate(MISSING_USER_ID)).andReturn(), 400, "RESERVATION_037",
                "500 件（存在しない担当でも 037）");
    }

    @Test
    @DisplayName("AC2-3 テンプレの更新: 他チームの ID は 036 → ライン 001 → 時刻 007 → 担当 057 → 重複 007")
    void order_templateUpdate() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-tu");
        Long otherLine = lineOfTeam(teamB);
        Long ownLine = lineOfTeam(teamA);
        UUID otherTemplate = templateRepository.save(templateOf(teamB, null, START, END, null)).getId();
        templateRepository.save(template(ownLine, START, END, null));
        UUID target = templateRepository.save(template(ownLine, LocalTime.of(14, 0), LocalTime.of(15, 0), operator))
                .getId();
        em.flush();
        em.clear();
        setAuth(operator);

        MvcResult otherGood = mockMvc.perform(patchTemplate(otherTemplate, staffAndTitle(operator))).andReturn();
        MvcResult otherBad = mockMvc.perform(patchTemplate(otherTemplate, staffAndTitle(bad))).andReturn();
        expectError(otherGood, 404, "RESERVATION_036", "他チームのテンプレ（正しい担当）");
        expectError(otherBad, 404, "RESERVATION_036", "他チームのテンプレ（不正な担当）");
        assertThat(body(otherBad)).as("担当の適否で応答が変わらない").isEqualTo(body(otherGood));

        Map<String, Object> withLine = staffAndTitle(bad);
        withLine.put("lineId", otherLine);
        expectError(mockMvc.perform(patchTemplate(target, withLine)).andReturn(), 404, "RESERVATION_001",
                "他チームのライン（担当が不正でも 001）");
        Map<String, Object> reversed = staffAndTitle(bad);
        reversed.put("startTime", "15:00");
        reversed.put("endTime", "14:00");
        expectError(mockMvc.perform(patchTemplate(target, reversed)).andReturn(), 400, "RESERVATION_007",
                "時刻の逆転（担当が不正でも先）");
        Map<String, Object> grid = staffAndTitle(bad);
        grid.put("startTime", "14:00");
        grid.put("endTime", "14:15");
        expectError(mockMvc.perform(patchTemplate(target, grid)).andReturn(), 400, "RESERVATION_022",
                "30 分グリッド違反（担当が不正でも先）");
        Map<String, Object> overlapBad = staffAndTitle(bad);
        overlapBad.put("startTime", "10:30");
        overlapBad.put("endTime", "11:30");
        expectError(mockMvc.perform(patchTemplate(target, overlapBad)).andReturn(), 422, STAFF_NOT_ASSIGNABLE,
                "担当が不正で重複もある（057 が先）");
        expectError(mockMvc.perform(patchTemplate(target, staffAndTitle(bad))).andReturn(), 422, STAFF_NOT_ASSIGNABLE,
                "担当だけが不正");
        assertTemplate(target, operator, TITLE, "057 までの失敗した更新で行が変わらない");
        // 重複 007 は変更後の形で判定するので、失敗時の巻き戻しはトランザクションに任せる。テストのトランザクションに
        // 参加したままでは巻き戻しを再現できないため、行が戻ることは ReservationTemplateStaffClearRollbackIT で確かめる。
        Map<String, Object> overlapGood = staffAndTitle(operator);
        overlapGood.put("startTime", "10:30");
        overlapGood.put("endTime", "11:30");
        expectError(mockMvc.perform(patchTemplate(target, overlapGood)).andReturn(), 400, "RESERVATION_007",
                "担当が正しく重複");
    }

    @Test
    @DisplayName("AC2-3 ラインの作成: 20 本で担当が不正でも上限 024、19 本なら通る。表示順 0・21 は 025、1・20 は通る")
    void order_lineCreate() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-lc");
        em.flush();
        em.clear();
        setAuth(operator);

        expectError(mockMvc.perform(createLine(bad, 0)).andReturn(), 400, "RESERVATION_025", "表示順 0（担当が不正でも 025）");
        expectError(mockMvc.perform(createLine(bad, 21)).andReturn(), 400, "RESERVATION_025", "表示順 21（担当が不正でも 025）");
        expectError(mockMvc.perform(createLine(bad, 1)).andReturn(), 422, STAFF_NOT_ASSIGNABLE, "担当だけが不正");
        expectStatus(mockMvc.perform(createLine(operator, 1)).andReturn(), 201, "表示順 1");
        expectStatus(mockMvc.perform(createLine(operator, 20)).andReturn(), 201, "表示順 20");
        for (int i = 0; i < 17; i++) {
            lineOfTeam(teamA);
        }
        em.flush();
        assertThat(count("reservation_lines")).isEqualTo(19);
        expectStatus(mockMvc.perform(createLine(operator, 1)).andReturn(), 201, "19 本 → 20 本目は通る");
        expectError(mockMvc.perform(createLine(bad, 1)).andReturn(), 400, "RESERVATION_024", "20 本（担当が不正でも 024）");
        expectError(mockMvc.perform(createLine(bad, 0)).andReturn(), 400, "RESERVATION_024",
                "20 本（表示順・担当が不正でも 024 が先）");
    }

    @Test
    @DisplayName("AC2-3 ラインの更新: 他チームの ID は 001(404) → 表示順 025 → 担当 057")
    void order_lineUpdate() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-lu");
        Long otherLine = lineOfTeam(teamB);
        Long target = lineFixture(operator);
        setAuth(operator);

        MvcResult otherGood = mockMvc.perform(patchLine(otherLine, lineStaffAndName(operator))).andReturn();
        MvcResult otherBad = mockMvc.perform(patchLine(otherLine, lineStaffAndName(bad))).andReturn();
        expectError(otherGood, 404, "RESERVATION_001", "他チームのライン（正しい担当）");
        expectError(otherBad, 404, "RESERVATION_001", "他チームのライン（不正な担当）");
        assertThat(body(otherBad)).as("担当の適否で応答が変わらない").isEqualTo(body(otherGood));

        Map<String, Object> order = lineStaffAndName(bad);
        order.put("displayOrder", 21);
        expectError(mockMvc.perform(patchLine(target, order)).andReturn(), 400, "RESERVATION_025",
                "表示順 21（担当が不正でも 025）");
        expectError(mockMvc.perform(patchLine(target, lineStaffAndName(bad))).andReturn(), 422, STAFF_NOT_ASSIGNABLE,
                "担当だけが不正");
        assertLine(target, operator, TITLE, "失敗した更新で行が変わらない");
    }

    @Test
    @DisplayName("AC2-3 枠の作成: 過去日 023 → 時刻 007/022 → 他チームのライン 001 → 担当 057")
    void order_slotCreate() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-sc");
        Long otherLine = lineOfTeam(teamB);
        em.flush();
        em.clear();
        setAuth(operator);

        Map<String, Object> past = slotBody(bad);
        past.put("slotDate", LocalDate.now().minusDays(2).toString());
        past.put("startTime", "11:00");
        past.put("endTime", "10:00");
        expectError(mockMvc.perform(json(post("/api/v1/teams/{teamId}/reservation-slots", teamA), past)).andReturn(),
                400, "RESERVATION_023", "過去日（時刻・担当が不正でも先）");
        Map<String, Object> reversed = slotBody(bad);
        reversed.put("startTime", "11:00");
        reversed.put("endTime", "10:00");
        reversed.put("lineId", otherLine);
        expectError(mockMvc.perform(json(post("/api/v1/teams/{teamId}/reservation-slots", teamA), reversed)).andReturn(),
                400, "RESERVATION_007", "時刻の逆転（ライン・担当が不正でも先）");
        Map<String, Object> grid = slotBody(bad);
        grid.put("endTime", "10:15");
        expectError(mockMvc.perform(json(post("/api/v1/teams/{teamId}/reservation-slots", teamA), grid)).andReturn(),
                400, "RESERVATION_022", "30 分グリッド違反（担当が不正でも先）");
        Map<String, Object> line = slotBody(bad);
        line.put("lineId", otherLine);
        expectError(mockMvc.perform(json(post("/api/v1/teams/{teamId}/reservation-slots", teamA), line)).andReturn(),
                404, "RESERVATION_001", "他チームのライン（担当が不正でも 001）");
        expectError(mockMvc.perform(createSlot(bad)).andReturn(), 422, STAFF_NOT_ASSIGNABLE, "担当だけが不正");
    }

    @Test
    @DisplayName("AC2-3 枠の更新: 他チームの ID は 002(404) → ライン 001 → 時刻 007 → 担当 057")
    void order_slotUpdate() throws Exception {
        Long bad = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-order-su");
        Long otherLine = lineOfTeam(teamB);
        Long target = slotFixture(operator);
        setAuth(teamBAdmin);
        Long otherSlot = idOf(mockMvc.perform(json(post("/api/v1/teams/{teamId}/reservation-slots", teamB),
                slotBody(null))).andReturn());
        setAuth(operator);

        MvcResult otherGood = mockMvc.perform(patchSlot(otherSlot, staffAndTitle(operator))).andReturn();
        MvcResult otherBad = mockMvc.perform(patchSlot(otherSlot, staffAndTitle(bad))).andReturn();
        expectError(otherGood, 404, "RESERVATION_002", "他チームの枠（正しい担当）");
        expectError(otherBad, 404, "RESERVATION_002", "他チームの枠（不正な担当）");
        assertThat(body(otherBad)).as("担当の適否で応答が変わらない").isEqualTo(body(otherGood));

        Map<String, Object> line = staffAndTitle(bad);
        line.put("lineId", otherLine);
        line.put("startTime", "11:00");
        line.put("endTime", "10:00");
        expectError(mockMvc.perform(patchSlot(target, line)).andReturn(), 404, "RESERVATION_001",
                "他チームのライン（時刻・担当が不正でも 001）");
        Map<String, Object> reversed = staffAndTitle(bad);
        reversed.put("startTime", "11:00");
        reversed.put("endTime", "10:00");
        expectError(mockMvc.perform(patchSlot(target, reversed)).andReturn(), 400, "RESERVATION_007",
                "時刻の逆転（担当が不正でも先）");
        Map<String, Object> grid = staffAndTitle(bad);
        grid.put("startTime", "10:00");
        grid.put("endTime", "10:15");
        expectError(mockMvc.perform(patchSlot(target, grid)).andReturn(), 400, "RESERVATION_022",
                "30 分グリッド違反（担当が不正でも先）");
        expectError(mockMvc.perform(patchSlot(target, staffAndTitle(bad))).andReturn(), 422, STAFF_NOT_ASSIGNABLE,
                "担当だけが不正");
        assertSlot(target, operator, TITLE, "失敗した更新で行が変わらない");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2-5: 操作者の認可
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2-5: 担当スタッフの権限だけの MEMBER・他チームの ADMIN・MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN は、予約の変更経路・テンプレ一覧・生成・臨時営業・営業時間の保存が 403 で行が変わらない")
    void operatorAuthorization_forbidden() throws Exception {
        Long staffMember = createSubject(Role.MEMBER_WITH_STAFF_GROUP, State.ACTIVE, "rsvstaff-op-staff");
        Long deputyWithoutPermission = createSubject(Role.DEPUTY_WITHOUT_PERMISSION, State.ACTIVE, "rsvstaff-op-deputy-ng");
        Long slot = slotFixture(operator);
        UUID template = templateFixture(operator);
        Long line = lineFixture(operator);
        Map<String, Long> operators = new LinkedHashMap<>();
        operators.put("担当スタッフの権限だけの MEMBER", staffMember);
        operators.put("他チームの ADMIN", teamBAdmin);
        // CMP-261225-0240: 予約の管理は ADMIN と MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN だけ（権限のない DEPUTY は 403）
        operators.put("MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN", deputyWithoutPermission);

        for (Map.Entry<String, Long> op : operators.entrySet()) {
            setAuth(op.getValue());
            long slots = count("reservation_slots");
            long templates = count("reservation_slot_templates");
            long lines = count("reservation_lines");
            Map<String, MockHttpServletRequestBuilder> requests = new LinkedHashMap<>();
            requests.put("枠の作成", createSlot(staffMember));
            requests.put("枠の更新", patchSlot(slot, staffAndTitle(staffMember)));
            requests.put("テンプレの作成", createTemplate(staffMember));
            requests.put("テンプレの更新", patchTemplate(template, staffAndTitle(staffMember)));
            requests.put("ラインの作成", createLine(staffMember, 1));
            requests.put("ラインの更新", patchLine(line, lineStaffAndName(staffMember)));
            requests.put("テンプレの一覧", get("/api/v1/teams/{teamId}/reservation-slot-templates", teamA));
            requests.put("手動 generate", json(post("/api/v1/teams/{teamId}/reservation-slot-templates/generate", teamA),
                    Map.of("weeks", 1)));
            requests.put("臨時営業", json(post("/api/v1/teams/{teamId}/reservation-slot-templates/generate-single-day",
                    teamA), Map.of("date", slotDate.toString())));
            requests.put("営業時間の保存", json(put("/api/v1/teams/{teamId}/reservation-settings/business-hours", teamA),
                    Map.of("hours", List.of(Map.of("dayOfWeek", "MON", "isOpen", true,
                            "openTime", "09:00", "closeTime", "18:00")))));
            for (Map.Entry<String, MockHttpServletRequestBuilder> req : requests.entrySet()) {
                MvcResult result = mockMvc.perform(req.getValue()).andReturn();
                assertThat(result.getResponse().getStatus()).as("%s %s: %s", op.getKey(), req.getKey(), body(result))
                        .isEqualTo(403);
            }
            assertThat(count("reservation_slots")).as("%s: 枠が増えない", op.getKey()).isEqualTo(slots);
            assertThat(count("reservation_slot_templates")).as("%s: テンプレが増えない", op.getKey()).isEqualTo(templates);
            assertThat(count("reservation_lines")).as("%s: ラインが増えない", op.getKey()).isEqualTo(lines);
            assertThat(count("reservation_business_hours")).as("%s: 営業時間が保存されない", op.getKey()).isZero();
            assertSlot(slot, operator, TITLE, op.getKey() + " 枠の更新");
            assertTemplate(template, operator, TITLE, op.getKey() + " テンプレの更新");
            assertLine(line, operator, TITLE, op.getKey() + " ラインの更新");
        }
    }

    @Test
    @DisplayName("AC2-5: MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN は予約の CRUD が通る（CMP-261225-0240 の予約管理の門）")
    void operatorAuthorization_deputyWithPermissionPasses() throws Exception {
        Long deputy = createSubject(Role.DEPUTY_WITH_PERMISSION, State.ACTIVE, "rsvstaff-op-deputy");
        Long slot = slotFixture(operator);
        UUID template = templateFixture(operator);
        Long line = lineFixture(operator);
        setAuth(deputy);
        expectStatus(mockMvc.perform(createSlot(deputy)).andReturn(), 201, "枠の作成");
        expectStatus(mockMvc.perform(patchSlot(slot, staffAndTitle(deputy))).andReturn(), 200, "枠の更新");
        expectStatus(mockMvc.perform(createTemplate(deputy)).andReturn(), 201, "テンプレの作成");
        expectStatus(mockMvc.perform(patchTemplate(template, staffAndTitle(deputy))).andReturn(), 200, "テンプレの更新");
        expectStatus(mockMvc.perform(createLine(deputy, 1)).andReturn(), 201, "ラインの作成");
        expectStatus(mockMvc.perform(patchLine(line, lineStaffAndName(deputy))).andReturn(), 200, "ラインの更新");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2-6: テンプレの clearStaffUserId
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2-6: clearStaffUserId の表（省略は据え置き・なれる人は変更・なれない人は 057・clear は送った担当より優先して外す）")
    void templateClear_table() throws Exception {
        Long eligible = createSubject(Role.MEMBER_WITH_STAFF_GROUP, State.ACTIVE, "rsvstaff-clear-ok");
        Long ineligible = createSubject(Role.MEMBER, State.ACTIVE, "rsvstaff-clear-ng");
        em.flush();
        em.clear();
        setAuth(operator);

        record Row(String label, Boolean clear, boolean sendStaff, Long staff, int status, Long expectedStaff) { }
        List<Row> rows = List.of(
                new Row("clear 省略・担当 省略 → 据え置き", null, false, null, 200, operator),
                new Row("clear false・担当 null → 据え置き", false, true, null, 200, operator),
                new Row("clear false・なれる人 → 変更", false, true, eligible, 200, eligible),
                new Row("clear 省略・同じ人（ADMIN）→ 検証して通る", null, true, operator, 200, operator),
                new Row("clear false・なれない人 → 057", false, true, ineligible, 422, operator),
                new Row("clear false・存在しない ID → 057", false, true, MISSING_USER_ID, 422, operator),
                new Row("clear true・担当 省略 → 外す", true, false, null, 200, null),
                new Row("clear true・担当 null → 外す", true, true, null, 200, null),
                new Row("clear true・なれる人 → 外す（clear 優先）", true, true, eligible, 200, null),
                new Row("clear true・なれない人 → 外す（057 にならない）", true, true, ineligible, 200, null),
                new Row("clear true・存在しない ID → 外す（057 にならない）", true, true, MISSING_USER_ID, 200, null));
        for (Row row : rows) {
            UUID template = templateFixture(operator);
            Map<String, Object> req = titleOnly(NEW_TITLE);
            if (row.clear() != null) {
                req.put("clearStaffUserId", row.clear());
            }
            if (row.sendStaff()) {
                req.put("staffUserId", row.staff());
            }
            MvcResult result = mockMvc.perform(patchTemplate(template, req)).andReturn();
            if (row.status() == 422) {
                expectError(result, 422, STAFF_NOT_ASSIGNABLE, row.label());
                assertTemplate(template, operator, TITLE, row.label());
            } else {
                expectStatus(result, row.status(), row.label());
                assertTemplate(template, row.expectedStaff(), NEW_TITLE, row.label());
                // 利用者 ID は BIGINT。共有 DB では先行クラスの固定 ID（ScopeContentFixture の 9_590_000_000L 台など）で
                // AUTO_INCREMENT が int の範囲を超えるため、JSON の数値（Integer か Long）を long に揃えて比べる。
                var staff = objectMapper.readTree(body(result)).path("data").path("template").path("staffUserId");
                if (row.expectedStaff() == null) {
                    assertThat(staff.isNull()).as("%s: 応答の担当は null", row.label()).isTrue();
                } else {
                    assertThat(staff.isIntegralNumber() && staff.canConvertToLong())
                            .as("%s: 応答の担当は整数の利用者ID", row.label()).isTrue();
                    assertThat(staff.longValue()).as("%s: 応答の担当", row.label()).isEqualTo(row.expectedStaff());
                }
            }
        }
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
                MembershipTestHelper.grantTeamDeputyPermission(em, id, teamA, "MANAGE_RESERVATIONS");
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
            case WITHDRAWING -> updateUser(id, "UPDATE users SET deleted_at = NOW() WHERE id = :uid");
            case SOFT_DELETED -> updateUser(id, "UPDATE users SET status = 'ARCHIVED', deleted_at = NOW() WHERE id = :uid");
            default -> throw new IllegalStateException(state.name());
        }
        return id;
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ（行の作成は担当なしで API を通し、担当は直接書き込む。担当者になれない人が残った行を作るため）
    // ═════════════════════════════════════════════════════════════════════

    private Long slotFixture(Long staff) throws Exception {
        setAuth(operator);
        Long id = idOf(mockMvc.perform(createSlot(null)).andReturn());
        em.createNativeQuery("UPDATE reservation_slots SET staff_user_id = :s WHERE id = :id")
                .setParameter("s", staff).setParameter("id", id).executeUpdate();
        em.flush();
        em.clear();
        return id;
    }

    private UUID templateFixture(Long staff) {
        UUID id = templateRepository.save(template(null, START, END, staff)).getId();
        em.flush();
        em.clear();
        return id;
    }

    private Long lineFixture(Long staff) throws Exception {
        Long id = lineOfTeam(teamA);
        em.createNativeQuery("UPDATE reservation_lines SET default_staff_user_id = :s, name = :n WHERE id = :id")
                .setParameter("s", staff).setParameter("n", TITLE).setParameter("id", id).executeUpdate();
        em.flush();
        em.clear();
        return id;
    }

    private Long lineOfTeam(Long teamId) {
        em.createNativeQuery("INSERT INTO reservation_lines (team_id, name, display_order, is_active, created_at, updated_at) "
                        + "VALUES (:tid, :name, 1, 1, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("name", "RSVSTAFF line").executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM reservation_lines WHERE team_id = :tid")
                .setParameter("tid", teamId).getSingleResult()).longValue();
    }

    private ReservationSlotTemplateEntity template(Long lineId, LocalTime start, LocalTime end, Long staff) {
        return templateOf(teamA, lineId, start, end, staff);
    }

    private ReservationSlotTemplateEntity templateOf(Long teamId, Long lineId, LocalTime start, LocalTime end,
                                                     Long staff) {
        return ReservationSlotTemplateEntity.builder()
                .teamId(teamId)
                .lineId(lineId)
                .dayOfWeek(ReservationDayOfWeek.MON)
                .startTime(start)
                .endTime(end)
                .staffUserId(staff)
                .title(TITLE)
                .createdBy(operator)
                .build();
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエスト
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> slotBody(Long staff) {
        Map<String, Object> req = new HashMap<>();
        req.put("staffUserId", staff);
        req.put("title", TITLE);
        req.put("slotDate", slotDate.toString());
        req.put("startTime", "10:00");
        req.put("endTime", "11:00");
        return req;
    }

    private MockHttpServletRequestBuilder createSlot(Long staff) throws Exception {
        return json(post("/api/v1/teams/{teamId}/reservation-slots", teamA), slotBody(staff));
    }

    private MockHttpServletRequestBuilder patchSlot(Long slotId, Map<String, Object> body) throws Exception {
        return json(patch("/api/v1/teams/{teamId}/reservation-slots/{id}", teamA, slotId), body);
    }

    private MockHttpServletRequestBuilder createTemplate(Long staff) throws Exception {
        return createTemplate(staff, LocalTime.of(10, 0), LocalTime.of(11, 0), null);
    }

    private MockHttpServletRequestBuilder createTemplate(Long staff, LocalTime start, LocalTime end, Long lineId)
            throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("dayOfWeek", "MON");
        req.put("startTime", start.toString());
        req.put("endTime", end.toString());
        req.put("staffUserId", staff);
        req.put("lineId", lineId);
        req.put("title", TITLE);
        return json(post("/api/v1/teams/{teamId}/reservation-slot-templates", teamA), req);
    }

    private MockHttpServletRequestBuilder patchTemplate(UUID templateId, Map<String, Object> body) throws Exception {
        return json(patch("/api/v1/teams/{teamId}/reservation-slot-templates/{id}", teamA, templateId), body);
    }

    private MockHttpServletRequestBuilder createLine(Long staff, int displayOrder) throws Exception {
        Map<String, Object> req = new HashMap<>();
        req.put("name", "RSVSTAFF 新ライン");
        req.put("displayOrder", displayOrder);
        req.put("defaultStaffUserId", staff);
        return json(post("/api/v1/teams/{teamId}/reservation-lines", teamA), req);
    }

    private MockHttpServletRequestBuilder patchLine(Long lineId, Map<String, Object> body) throws Exception {
        return json(patch("/api/v1/teams/{teamId}/reservation-lines/{id}", teamA, lineId), body);
    }

    private static Map<String, Object> staffAndTitle(Long staff) {
        Map<String, Object> req = titleOnly(NEW_TITLE);
        req.put("staffUserId", staff);
        return req;
    }

    private static Map<String, Object> titleOnly(String title) {
        Map<String, Object> req = new HashMap<>();
        req.put("title", title);
        return req;
    }

    private static Map<String, Object> lineStaffAndName(Long staff) {
        Map<String, Object> req = new HashMap<>();
        req.put("name", NEW_TITLE);
        req.put("defaultStaffUserId", staff);
        return req;
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検査
    // ═════════════════════════════════════════════════════════════════════

    private void assertSlot(Long slotId, Long staff, String title, String label) {
        em.flush();
        em.clear();
        Object[] row = (Object[]) em.createNativeQuery("SELECT staff_user_id, title FROM reservation_slots WHERE id = :id")
                .setParameter("id", slotId).getSingleResult();
        assertThat(row[0] == null ? null : ((Number) row[0]).longValue()).as("%s: 枠の担当", label).isEqualTo(staff);
        assertThat(row[1]).as("%s: 枠のタイトル", label).isEqualTo(title);
    }

    private void assertTemplate(UUID templateId, Long staff, String title, String label) {
        em.flush();
        em.clear();
        ReservationSlotTemplateEntity after = templateRepository.findById(templateId).orElseThrow();
        assertThat(after.getStaffUserId()).as("%s: テンプレの担当", label).isEqualTo(staff);
        assertThat(after.getTitle()).as("%s: テンプレのタイトル", label).isEqualTo(title);
    }

    private void assertLine(Long lineId, Long staff, String name, String label) {
        em.flush();
        em.clear();
        Object[] row = (Object[]) em.createNativeQuery(
                        "SELECT default_staff_user_id, name FROM reservation_lines WHERE id = :id")
                .setParameter("id", lineId).getSingleResult();
        assertThat(row[0] == null ? null : ((Number) row[0]).longValue()).as("%s: ラインの担当", label).isEqualTo(staff);
        assertThat(row[1]).as("%s: ラインの名前", label).isEqualTo(name);
    }

    private void expectStaffNotAssignable(MvcResult result, String label) throws Exception {
        expectError(result, 422, STAFF_NOT_ASSIGNABLE, label);
    }

    private static void expectError(MvcResult result, int status, String code, String label) throws Exception {
        String body = body(result);
        assertThat(result.getResponse().getStatus()).as("%s: %s", label, body).isEqualTo(status);
        assertThat(errorCode(result)).as("%s: %s", label, body).isEqualTo(code);
    }

    private static void expectStatus(MvcResult result, int status, String label) throws Exception {
        assertThat(result.getResponse().getStatus()).as("%s: %s", label, body(result)).isEqualTo(status);
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private static String errorCode(MvcResult result) throws Exception {
        try {
            return JsonPath.read(body(result), "$.error.code");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Long idOf(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(201);
        return ((Number) JsonPath.read(body(result), "$.data.id")).longValue();
    }

    private long count(String table) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM " + table + " WHERE team_id = :tid")
                .setParameter("tid", teamA).getSingleResult()).longValue();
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
                                + "VALUES (:email, :emailLookup, 'RSVSTAFF', 'テスト', 'RSVSTAFF テスト', 'ACTIVE', "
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
                                + "CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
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
                                + "CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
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
