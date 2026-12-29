package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.context.transaction.AfterTransaction;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * 労働基準法34条の休憩不足の警告 API 契約テスト（CMP-260909-2155・設計 F03.5 §11.3.6）。
 *
 * <p>{@code GET /api/v1/shifts/schedules/{scheduleId}/break-warnings} が、同じシフト表の割当から
 * （メンバー, 勤務日）ごとの休憩不足を返すこと、警告は割当の保存を止めないこと、閲覧は管理者の形に限ることを固定する。
 * 判定の境界値は単体テスト {@code ShiftBreakRequirementEvaluatorTest} が固定する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("休憩不足の警告 API 契約テスト（CMP-260909-2155）")
class ShiftBreakWarningContractIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();


    private static final LocalDate DAY = LocalDate.of(2026, 3, 2);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShiftScheduleRepository scheduleRepository;

    @Autowired
    private ShiftSlotRepository slotRepository;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private CacheManager cacheManager;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long adminId;
    private Long memberId;
    private Long supporterId;
    private Long outsiderId;
    private Long workerId;
    private Long worker2Id;
    private Long scheduleId;

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamId = insertTeam("休憩判定 チーム");
        otherTeamId = insertTeam("休憩判定 別チーム");
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        adminId = insertUser("break-admin@example.com");
        memberId = insertUser("break-member@example.com");
        supporterId = insertUser("break-supporter@example.com");
        outsiderId = insertUser("break-outsider@example.com");
        workerId = insertUser("break-worker@example.com");
        worker2Id = insertUser("break-worker2@example.com");

        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, workerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, worker2Id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);

        scheduleId = insertSchedule(teamId, ShiftScheduleStatus.PUBLISHED);
        em.flush();
        em.clear();
        setAuth(adminId);
    }

    @AfterEach
    void tearDown() {
        // フラグのキャッシュはシングルトン Bean が持ち、@Transactional のロールバック対象外のため落とす。
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("AC-1/AC-4 8時間勤務で休憩30分のメンバー・日だけが警告され、12:00-15:00と16:00-20:00の2本は警告されない")
    void 休憩不足のメンバー日だけを返す() throws Exception {
        Long morning = insertSlot(scheduleId, DAY, "09:00", "13:00", false, List.of(workerId));
        Long afternoon = insertSlot(scheduleId, DAY, "13:30", "17:30", false, List.of(workerId));
        insertSlot(scheduleId, DAY, "12:00", "15:00", false, List.of(worker2Id));
        insertSlot(scheduleId, DAY, "16:00", "20:00", false, List.of(worker2Id));

        MockHttpServletResponse response = breakWarnings(scheduleId);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        JsonNode data = json(response).at("/data");
        assertThat(data.size()).isEqualTo(1);
        JsonNode warning = data.get(0);
        assertThat(warning.path("code").asText()).isEqualTo("BREAK_TIME_SHORTAGE");
        assertThat(warning.path("userId").asLong()).isEqualTo(workerId);
        assertThat(warning.path("workDate").asText()).isEqualTo("2026-03-02");
        assertThat(warning.path("workMinutes").asLong()).isEqualTo(480);
        assertThat(warning.path("breakMinutes").asLong()).isEqualTo(30);
        assertThat(warning.path("requiredBreakMinutes").asInt()).isEqualTo(45);
        assertThat(warning.path("slotIds").get(0).asLong()).isEqualTo(morning);
        assertThat(warning.path("slotIds").get(1).asLong()).isEqualTo(afternoon);
    }

    @Test
    @DisplayName("AC-2/AC-5 日をまたぐ9時間の枠は開始日の勤務として60分の休憩不足になる")
    void 日またぎ枠は開始日に60分の警告() throws Exception {
        insertSlot(scheduleId, DAY, "22:00", "07:00", true, List.of(workerId));

        JsonNode data = json(breakWarnings(scheduleId)).at("/data");

        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("workDate").asText()).isEqualTo("2026-03-02");
        assertThat(data.get(0).path("workMinutes").asLong()).isEqualTo(540);
        assertThat(data.get(0).path("requiredBreakMinutes").asInt()).isEqualTo(60);
    }

    @Test
    @DisplayName("AC-6 別のシフト表の枠・論理削除済みの枠は合算しない（同じシフト表の6時間ちょうどは警告なし）")
    void 別シフト表と削除済み枠は数えない() throws Exception {
        insertSlot(scheduleId, DAY, "09:00", "15:00", false, List.of(workerId));
        Long deleted = insertSlot(scheduleId, DAY, "15:00", "17:00", false, List.of(workerId));
        softDelete(deleted);
        Long otherSchedule = insertSchedule(teamId, ShiftScheduleStatus.PUBLISHED);
        insertSlot(otherSchedule, DAY, "15:00", "18:00", false, List.of(workerId));

        MockHttpServletResponse response = breakWarnings(scheduleId);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(json(response).at("/data").isArray()).isTrue();
        assertThat(json(response).at("/data").size()).isZero();
    }

    @Test
    @DisplayName("AC-7 警告は保存を止めない: 休憩0分で7時間になる割当も200で保存され、その後の警告一覧に現れる")
    void 警告は割当の保存を止めない() throws Exception {
        insertSlot(scheduleId, DAY, "09:00", "12:00", false, List.of(workerId));
        Long adjacent = insertSlot(scheduleId, DAY, "12:00", "16:00", false, List.of());
        assertThat(json(breakWarnings(scheduleId)).at("/data").size()).isZero();

        MockHttpServletResponse assigned = assign(adjacent, workerId);

        assertThat(assigned.getStatus()).as(assigned.getContentAsString()).isEqualTo(200);
        assertThat(json(assigned).at("/data/assignedUserIds/0").asLong()).isEqualTo(workerId);
        JsonNode data = json(breakWarnings(scheduleId)).at("/data");
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("workMinutes").asLong()).isEqualTo(420);
        assertThat(data.get(0).path("breakMinutes").asLong()).isZero();
    }

    @Test
    @DisplayName("AC-8 認可: 一般メンバー・SUPPORTERは403、部外者・不在は404、未公開は一般メンバーにも404")
    void 認可の作り分け() throws Exception {
        insertSlot(scheduleId, DAY, "09:00", "17:00", false, List.of(workerId));
        Long draft = insertSchedule(teamId, ShiftScheduleStatus.DRAFT);

        setAuth(memberId);
        assertError(breakWarnings(scheduleId), 403, "COMMON_002");
        assertError(breakWarnings(draft), 404, "SHIFT_001");
        setAuth(supporterId);
        assertError(breakWarnings(scheduleId), 403, "COMMON_002");
        assertError(breakWarnings(draft), 403, "COMMON_002");
        setAuth(outsiderId);
        assertError(breakWarnings(scheduleId), 404, "SHIFT_001");
        setAuth(adminId);
        assertError(breakWarnings(Long.MAX_VALUE), 404, "SHIFT_001");
        assertThat(breakWarnings(draft).getStatus()).as("管理者は未公開のシフト表も見られる").isEqualTo(200);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletResponse breakWarnings(Long schedule) throws Exception {
        return mockMvc.perform(get("/api/v1/shifts/schedules/{id}/break-warnings", schedule))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse assign(Long slotId, Long userId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("addUserIds", List.of(userId));
        body.put("removeUserIds", List.of());
        body.put("slotVersion", versionOf(slotId));
        return mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        assertThat(json(response).at("/error/code").asText()).isEqualTo(code);
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString());
    }

    private long versionOf(Long slotId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT version FROM shift_slots WHERE id = :id")
                .setParameter("id", slotId).getSingleResult()).longValue();
    }

    private void softDelete(Long slotId) {
        em.flush();
        em.createNativeQuery("UPDATE shift_slots SET deleted_at = UTC_TIMESTAMP() WHERE id = :id")
                .setParameter("id", slotId).executeUpdate();
        em.clear();
    }

    private Long insertSlot(Long schedule, LocalDate date, String start, String end, boolean endsNextDay,
                            List<Long> assigned) {
        ShiftSlotEntity slot = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(schedule)
                .slotDate(date)
                .startTime(LocalTime.parse(start))
                .endTime(LocalTime.parse(end))
                .endsNextDay(endsNextDay)
                .requiredCount(5)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(assigned))
                .build());
        em.flush();
        return slot.getId();
    }

    private Long insertSchedule(Long team, ShiftScheduleStatus status) {
        ShiftScheduleEntity schedule = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(team)
                .title("休憩判定テスト用スケジュール")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                .status(status)
                .publishedAt(status == ShiftScheduleStatus.DRAFT ? null : LocalDateTime.of(2026, 2, 20, 10, 0))
                .createdBy(adminId)
                .build());
        em.flush();
        return schedule.getId();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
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
                                + "VALUES (:email, :emailLookup, '休憩', 'テスト', '休憩 テスト', 'ACTIVE', "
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
        String slug = "c1821-s-" + java.util.UUID.randomUUID().toString().substring(0, 22);
        Long id = committedLifecycleFixture().execute(status -> {
            em.createNativeQuery("""
                    INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at)
                    VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())
                    """).setParameter("name", name).setParameter("slug", slug).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                    .setParameter("slug", slug).getSingleResult()).longValue();
        });
        committedLifecycleTeams.put(id, slug);
        return id;
    }
    /** PRIMARYの独立照会から見える親だけをcommitする。ユーザー・業務行は従来どおりテストTXでrollbackする。 */
    private TransactionTemplate committedLifecycleFixture() {
        TransactionTemplate template = new TransactionTemplate(lifecycleTransactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    @AfterTransaction
    void cleanCommittedLifecycleParents() {
        committedLifecycleFixture().executeWithoutResult(status -> {
            for (var entry : committedLifecycleTeams.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("この試験がcommitしたチームのIDとslugが一致する").isEqualTo(1L);
                em.createNativeQuery("DELETE FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
        });
        committedLifecycleTeams.clear();
    }

}
