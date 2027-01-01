package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftAssignmentRunEntity;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftAssignmentRunRepository;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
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
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261125-2115 AC-14・AC-15・AC-34 — 自動割当（E5 確定・E5' 実行）の重なり判定（試練 / red 先行）。
 *
 * <p>自動割当は {@code FEATURE_SHIFT_AUTO_ASSIGN_ENABLED}（既定 OFF）で塞がれているため、フィクスチャでフラグを ON にして走らせる
 * （金型: {@code ShiftAutoAssignScopeContractIT}。ゲート自体は {@code ShiftAutoAssignFeatureGateContractIT} が担う）。</p>
 *
 * <ul>
 *   <li>AC-14: 確定で、選ばれた提案のうち 1 件でも既存の割当と重なるか、選ばれた提案どうしが重なれば 409 SHIFT_042＋conflicts。
 *       提案の状態も枠の JSON も変わらない</li>
 *   <li>AC-15: 実行（提案の生成）が、同じ人を重なる 2 枠へ提案しない・既存の割当とも重ならない。外した候補は
 *       {@code warnings} に {@code ASSIGNMENT_OVERLAP} として出す</li>
 *   <li>AC-34: すでに CONFIRMED の id をもう一度確定しても冪等で、手動で外した人が戻らない（重なりの 409 にもならない）</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2115 AC-14/15/34: 自動割当（E5/E5'）の重なり判定 契約テスト")
class ShiftAutoAssignOverlapContractIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();


    private static final LocalDate DAY = LocalDate.of(2026, 11, 2);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftAssignmentRunRepository runRepository;
    @Autowired
    private ShiftAssignmentRepository assignmentRepository;
    @Autowired
    private ShiftRequestRepository requestRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long workerId;
    private Long worker2Id;
    private Long scheduleId;
    private Long confirmedRunId;

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamId = insertTeam("AC14 自動割当重なり チーム");
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_AUTO_ASSIGN_ENABLED");
        adminId = insertUser("ac14-admin@example.com");
        workerId = insertUser("ac14-worker@example.com");
        worker2Id = insertUser("ac14-worker2@example.com");
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, workerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, worker2Id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title("AC14 自動割当重なり")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 11, 1))
                .endDate(LocalDate.of(2026, 11, 7))
                .status(ShiftScheduleStatus.ADJUSTING)
                .createdBy(adminId)
                .build()).getId();
        confirmedRunId = runRepository.save(ShiftAssignmentRunEntity.builder()
                .scheduleId(scheduleId)
                .strategy(AssignmentStrategyType.GREEDY_V1)
                .status(ShiftAssignmentRunStatus.CONFIRMED)
                .triggeredBy(adminId)
                .slotsTotal(1)
                .slotsFilled(0)
                .build()).getId();
        em.flush();
        em.clear();
        setAuth(adminId);
    }

    @AfterEach
    void tearDown() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-14: 確定（E5）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-14 選んだ提案が既存の割当と重なれば409 SHIFT_042＋conflicts で、提案の状態も枠のJSONも変わらない")
    void AC_14_既存の割当と重なる提案の確定は409() throws Exception {
        Long existing = insertSlot(9, 12, List.of(workerId));
        Long proposed = insertSlot(11, 14, List.of());
        Long proposal = insertAssignment(proposed, workerId, ShiftAssignmentStatus.PROPOSED);

        MockHttpServletResponse response = confirm(proposal);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
        assertThat(body.at("/error/details/conflicts").size()).isEqualTo(1);
        assertThat(body.at("/error/details/conflicts/0/userId").asLong()).isEqualTo(workerId);
        assertThat(body.at("/error/details/conflicts/0/slotId").asLong()).isEqualTo(existing);
        assertThat(statusOf(proposal)).isEqualTo(ShiftAssignmentStatus.PROPOSED);
        assertThat(assignedOf(proposed)).isEmpty();
        assertThat(assignedOf(existing)).containsExactly(workerId);
    }

    @Test
    @DisplayName("AC-14 選んだ提案どうしが重なれば409 SHIFT_042＋conflicts で、どちらの提案も確定されず枠のJSONも変わらない")
    void AC_14_提案どうしが重なる確定は409() throws Exception {
        Long slotB = insertSlot(11, 14, List.of());
        Long slotC = insertSlot(13, 16, List.of());
        Long proposalB = insertAssignment(slotB, workerId, ShiftAssignmentStatus.PROPOSED);
        Long proposalC = insertAssignment(slotC, workerId, ShiftAssignmentStatus.PROPOSED);

        MockHttpServletResponse response = confirm(proposalB, proposalC);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
        JsonNode conflicts = body.at("/error/details/conflicts");
        assertThat(conflicts.size()).isEqualTo(1);
        assertThat(conflicts.get(0).path("userId").asLong()).isEqualTo(workerId);
        assertThat(conflicts.get(0).path("slotId").asLong()).isIn(slotB, slotC);
        assertThat(statusOf(proposalB)).isEqualTo(ShiftAssignmentStatus.PROPOSED);
        assertThat(statusOf(proposalC)).isEqualTo(ShiftAssignmentStatus.PROPOSED);
        assertThat(assignedOf(slotB)).isEmpty();
        assertThat(assignedOf(slotC)).isEmpty();
    }

    @Test
    @DisplayName("AC-14 重ならない提案の確定は200で、枠のJSONに反映される（機能の非回帰）")
    void AC_14_重ならない提案の確定は200() throws Exception {
        Long slotB = insertSlot(9, 12, List.of());
        Long slotC = insertSlot(13, 16, List.of());
        Long proposalB = insertAssignment(slotB, workerId, ShiftAssignmentStatus.PROPOSED);
        Long proposalC = insertAssignment(slotC, workerId, ShiftAssignmentStatus.PROPOSED);

        MockHttpServletResponse response = confirm(proposalB, proposalC);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(slotB)).containsExactly(workerId);
        assertThat(assignedOf(slotC)).containsExactly(workerId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-34: 再確定は冪等
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-34 すでにCONFIRMEDの提案を再確定しても冪等で、手動で外した人が戻ってこない")
    void AC_34_再確定は冪等で外した人が戻らない() throws Exception {
        Long slotB = insertSlot(9, 12, List.of());
        Long proposalB = insertAssignment(slotB, workerId, ShiftAssignmentStatus.PROPOSED);
        assertThat(confirm(proposalB).getStatus()).isEqualTo(200);
        assertThat(assignedOf(slotB)).containsExactly(workerId);
        // 手動で外す
        MockHttpServletResponse removed = removeManually(slotB, workerId);
        assertThat(removed.getStatus()).as(removed.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(slotB)).isEmpty();

        MockHttpServletResponse again = confirm(proposalB);

        assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(slotB)).as("外した人が戻らない").isEmpty();
    }

    @Test
    @DisplayName("AC-34 再確定は、いまは別の枠と重なる人を手動で足していても409にならず、何も変えない（新たに確定するPROPOSEDだけを判定する）")
    void AC_34_再確定は既に確定済みの提案を判定しない() throws Exception {
        Long slotB = insertSlot(9, 12, List.of());
        Long proposalB = insertAssignment(slotB, workerId, ShiftAssignmentStatus.PROPOSED);
        assertThat(confirm(proposalB).getStatus()).isEqualTo(200);
        assertThat(removeManually(slotB, workerId).getStatus()).isEqualTo(200);
        // その後 worker を、B と重なる別の枠へ手動で入れた
        Long other = insertSlot(10, 13, List.of(workerId));

        MockHttpServletResponse again = confirm(proposalB);

        assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(slotB)).isEmpty();
        assertThat(assignedOf(other)).containsExactly(workerId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-15: 実行（E5'）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-15 日単位の希望を出した人を、同じ日の重なる2枠へ同時に提案しない。外した枠は warnings に ASSIGNMENT_OVERLAP で出す")
    void AC_15_重なる2枠へ同じ人を提案しない() throws Exception {
        Long a = insertSlot(9, 12, List.of(), 1);
        Long b = insertSlot(11, 14, List.of(), 1);
        Long c = insertSlot(15, 18, List.of(), 1);
        insertDayRequest(workerId, DAY);

        MockHttpServletResponse response = runAutoAssign();

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(201);
        JsonNode data = objectMapper.readTree(response.getContentAsString()).path("data");
        List<Long> proposedSlots = new ArrayList<>();
        for (JsonNode p : data.path("assignments")) {
            if (p.path("userId").asLong() == workerId) {
                proposedSlots.add(p.path("slotId").asLong());
            }
        }
        assertThat(proposedSlots.contains(a) && proposedSlots.contains(b))
                .as("A(9-12) と B(11-14) の両方へは提案しない").isFalse();
        assertThat(proposedSlots.stream().filter(id -> id.equals(a) || id.equals(b)).count())
                .as("重なる A と B のうち提案されるのは 1 枠").isEqualTo(1);
        assertThat(proposedSlots).as("重ならない C は提案される").contains(c);

        Long dropped = proposedSlots.contains(a) ? b : a;
        boolean warned = false;
        for (JsonNode w : data.path("warnings")) {
            if ("ASSIGNMENT_OVERLAP".equals(w.path("code").asText())
                    && w.path("slotId").asLong() == dropped
                    && w.path("userId").asLong() == workerId) {
                warned = true;
            }
        }
        assertThat(warned).as("外した枠 " + dropped + " の ASSIGNMENT_OVERLAP 警告").isTrue();
    }

    @Test
    @DisplayName("AC-15 すでに割当済みの枠と重なる枠へは提案しない（既存の割当とも重ならない）")
    void AC_15_既存の割当とも重ならない() throws Exception {
        Long existing = insertSlot(9, 12, List.of(workerId), 1);
        Long overlapping = insertSlot(11, 14, List.of(), 1);
        // 枠指定の希望（overlapping だけ）。existing は候補にならない。
        insertSlotRequest(workerId, overlapping, DAY);

        MockHttpServletResponse response = runAutoAssign();

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(201);
        JsonNode data = objectMapper.readTree(response.getContentAsString()).path("data");
        for (JsonNode p : data.path("assignments")) {
            assertThat(p.path("slotId").asLong()).as("既存の割当と重なる枠へは提案しない").isNotEqualTo(overlapping);
        }
        boolean warned = false;
        for (JsonNode w : data.path("warnings")) {
            if ("ASSIGNMENT_OVERLAP".equals(w.path("code").asText())
                    && w.path("slotId").asLong() == overlapping
                    && w.path("userId").asLong() == workerId) {
                warned = true;
            }
        }
        assertThat(warned).as("外した候補の ASSIGNMENT_OVERLAP 警告").isTrue();
        assertThat(existing).isNotNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletResponse confirm(Long... assignmentIds) throws Exception {
        em.flush();
        em.clear();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", confirmedRunId);
        body.put("assignmentIds", List.of(assignmentIds));
        body.put("scheduleVersion", 0);
        return mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse runAutoAssign() throws Exception {
        em.flush();
        em.clear();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("strategy", AssignmentStrategyType.GREEDY_V1.name());
        return mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", scheduleId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse removeManually(Long slotId, Long userId) throws Exception {
        em.flush();
        long version = ((Number) em.createNativeQuery("SELECT version FROM shift_slots WHERE id = :id")
                .setParameter("id", slotId).getSingleResult()).longValue();
        em.clear();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("addUserIds", List.of());
        body.put("removeUserIds", List.of(userId));
        body.put("slotVersion", (int) version);
        return mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private ShiftAssignmentStatus statusOf(Long assignmentId) {
        em.flush();
        em.clear();
        return assignmentRepository.findById(assignmentId).orElseThrow().getStatus();
    }

    private List<Long> assignedOf(Long slotId) {
        em.flush();
        em.clear();
        return ShiftAssignedUserIds.parse(slotRepository.findById(slotId).orElseThrow().getAssignedUserIds());
    }

    private Long insertSlot(int startHour, int endHour, List<Long> assigned) {
        return insertSlot(startHour, endHour, assigned, 5);
    }

    private Long insertSlot(int startHour, int endHour, List<Long> assigned, int required) {
        Long id = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId)
                .slotDate(DAY)
                .startTime(LocalTime.of(startHour, 0))
                .endTime(LocalTime.of(endHour, 0))
                .requiredCount(required)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(assigned))
                .build()).getId();
        em.flush();
        return id;
    }

    private Long insertAssignment(Long slotId, Long userId, ShiftAssignmentStatus status) {
        Long id = assignmentRepository.save(ShiftAssignmentEntity.builder()
                .slotId(slotId).userId(userId).runId(confirmedRunId)
                .status(status).assignedBy(adminId).build()).getId();
        em.flush();
        return id;
    }

    private void insertDayRequest(Long userId, LocalDate date) {
        requestRepository.save(ShiftRequestEntity.builder()
                .scheduleId(scheduleId).userId(userId).slotId(null).slotDate(date)
                .preference(ShiftPreference.PREFERRED).build());
        em.flush();
    }

    private void insertSlotRequest(Long userId, Long slotId, LocalDate date) {
        requestRepository.save(ShiftRequestEntity.builder()
                .scheduleId(scheduleId).userId(userId).slotId(slotId).slotDate(date)
                .preference(ShiftPreference.PREFERRED).build());
        em.flush();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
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

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'AC14', 'テスト', 'AC14 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup()).executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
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
