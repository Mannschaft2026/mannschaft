package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftAssignmentRunEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftAssignmentRunRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261125-2115 AC-17・AC-18・AC-35 — 同じシフト表への同時の割当操作でも重なりが残らないことの並行契約テスト
 * （試練 / red 先行。実 MySQL）。
 *
 * <p>同じシフト表の割当操作は、親スケジュールの {@code FOR UPDATE} で直列化され、後着は先着のコミットを
 * 「現在読み取り」で見て拒否される（金型: {@code ShiftSlotMoveConcurrentOverlapIT}）。本クラスは、
 * 親ロックを保持するスレッドの背後に 2 本の要求を並べてから解放し、<b>ちょうど 1 本が 200、もう 1 本が 409 SHIFT_042</b>で、
 * DB に重なりが残らないことを固定する。</p>
 *
 * <ul>
 *   <li>AC-17: 同じ人を、同じシフト表の重なる別々の枠へ同時に PATCH（差分割当）</li>
 *   <li>AC-18: 移動（E2）と追加、交代の承認（E6）と追加</li>
 *   <li>AC-35: 自動割当の確定（E5）と手動追加</li>
 * </ul>
 *
 * <p>本クラスはテストメソッドをトランザクションで包まない（各スレッドが独立 TX）。所有行だけを後始末する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2115 AC-17/18/35: 同時の割当操作でも重なりが残らない（並行契約）")
class ShiftSlotAssignOverlapConcurrencyIT extends AbstractMySqlIntegrationTest {

    private static final String AUTO_ASSIGN_FLAG = "FEATURE_SHIFT_AUTO_ASSIGN_ENABLED";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 2);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private PlatformTransactionManager txManager;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftSwapRequestRepository swapRepository;
    @Autowired
    private ShiftAssignmentRunRepository runRepository;
    @Autowired
    private ShiftAssignmentRepository assignmentRepository;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long workerId;
    private Long otherId;
    private Long scheduleId;
    private Optional<Boolean> originalAutoAssignFlag = Optional.empty();

    @BeforeEach
    void setUp() {
        originalAutoAssignFlag = featureFlagRepository.findByFlagKey(AUTO_ASSIGN_FLAG)
                .map(FeatureFlagEntity::getIsEnabled);
        long nonce = System.nanoTime();
        teamId = insertTeam("AC17 並行重なり チーム" + nonce);
        adminId = insertUser("ac17-admin-" + nonce + "@example.com");
        workerId = insertUser("ac17-worker-" + nonce + "@example.com");
        otherId = insertUser("ac17-other-" + nonce + "@example.com");
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, workerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, otherId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        });
        scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title("AC17 並行重なり")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 11, 1))
                .endDate(LocalDate.of(2026, 11, 7))
                .status(ShiftScheduleStatus.ADJUSTING)
                .requestDeadline(LocalDateTime.of(2099, 1, 1, 0, 0))
                .createdBy(adminId)
                .build()).getId();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        // 自動割当フラグは確定の並行試験だけが ON にする。元の状態へ戻す（他の試験へ漏らさない）。
        featureFlagRepository.findByFlagKey(AUTO_ASSIGN_FLAG).ifPresent(flag -> {
            if (originalAutoAssignFlag.isPresent()) {
                flag.updateFlag(originalAutoAssignFlag.get(), null);
                featureFlagRepository.save(flag);
            } else {
                featureFlagRepository.delete(flag);
            }
        });
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        jdbcTemplate.update("DELETE FROM shift_assignments WHERE slot_id IN "
                + "(SELECT id FROM shift_slots WHERE schedule_id = ?)", scheduleId);
        jdbcTemplate.update("DELETE FROM shift_swap_requests WHERE slot_id IN "
                + "(SELECT id FROM shift_slots WHERE schedule_id = ?)", scheduleId);
        jdbcTemplate.update("DELETE FROM shift_assignment_runs WHERE schedule_id = ?", scheduleId);
        jdbcTemplate.update("DELETE FROM shift_slots WHERE schedule_id = ?", scheduleId);
        jdbcTemplate.update("DELETE FROM shift_schedules WHERE id = ?", scheduleId);
        jdbcTemplate.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
        jdbcTemplate.update("DELETE FROM memberships WHERE user_id IN (?, ?, ?)", adminId, workerId, otherId);
        jdbcTemplate.update("DELETE FROM users WHERE id IN (?, ?, ?)", adminId, workerId, otherId);
        jdbcTemplate.update("DELETE FROM teams WHERE id = ?", teamId);
    }

    @Test
    @DisplayName("AC-17 同じ人を同じシフト表の重なる別々の枠へ同時にPATCHすると、ちょうど1本が200・もう1本が409 SHIFT_042で、DBに重なりが残らない")
    void AC_17_重なる別々の枠への同時追加はちょうど1本だけ成功する() throws Exception {
        Long x = insertSlot(9, 12, List.of());
        Long s = insertSlot(11, 14, List.of());

        List<MockHttpServletResponse> responses = raceBehindParent(
                () -> patchAssign(x, workerId), () -> patchAssign(s, workerId));

        assertExactlyOneSucceeds(responses);
        assertThat(assignedOf(x).contains(workerId) && assignedOf(s).contains(workerId))
                .as("重なる 2 枠の両方に入っていない").isFalse();
        assertThat(assignedOf(x).size() + assignedOf(s).size()).as("どちらか 1 枠には入っている").isEqualTo(1);
    }

    @Test
    @DisplayName("AC-18 移動（X→Y）と、Yと重なる枠Zへの追加を同時に行っても、ちょうど1本だけ成功し、重なりが残らない")
    void AC_18_移動と追加の同時実行でも重なりが残らない() throws Exception {
        Long x = insertSlot(9, 12, List.of(workerId));
        Long y = insertSlot(13, 17, List.of());
        Long z = insertSlot(15, 18, List.of());
        long vx = versionOf(x);
        long vy = versionOf(y);

        List<MockHttpServletResponse> responses = raceBehindParent(
                () -> move(x, y, workerId, vx, vy), () -> patchAssign(z, workerId));

        assertExactlyOneSucceeds(responses);
        assertThat(assignedOf(y).contains(workerId) && assignedOf(z).contains(workerId))
                .as("Y と Z（重なる）の両方に入っていない").isFalse();
    }

    @Test
    @DisplayName("AC-18 交代の承認（a→c で X）と、Xと重なる枠Zへの c の追加を同時に行っても、ちょうど1本だけ成功し、重なりが残らない")
    void AC_18_交代承認と追加の同時実行でも重なりが残らない() throws Exception {
        // 交代の承認は公開済み（PUBLISHED）のシフト表だけが受け付ける（非公開表は SHIFT_012 で拒否）。
        jdbcTemplate.update(
                "UPDATE shift_schedules SET status = 'PUBLISHED', published_at = NOW() WHERE id = ?", scheduleId);
        Long x = insertSlot(9, 12, List.of(workerId));
        Long z = insertSlot(11, 14, List.of());
        Long swapId = swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(x).requesterId(workerId).accepterId(otherId)
                // CMP-261223-1753: 承認時にも指名を確かめるので、受諾者 other を指名した依頼にする。
                .recipientMode("SPECIFIC").targetUserIds("[" + otherId + "]")
                .status(SwapRequestStatus.ACCEPTED).reason("AC18 交代").build()).getId();

        List<MockHttpServletResponse> responses = raceBehindParent(
                () -> approveSwap(swapId), () -> patchAssign(z, otherId));

        assertExactlyOneSucceeds(responses);
        assertThat(assignedOf(x).contains(otherId) && assignedOf(z).contains(otherId))
                .as("交代の受諾者が X と Z（重なる）の両方に入っていない").isFalse();
    }

    @Test
    @DisplayName("AC-35 自動割当の確定と、確定先と重なる枠への手動追加を同時に行っても、ちょうど1本だけ成功し、重なりが残らない")
    void AC_35_確定と手動追加の同時実行でも重なりが残らない() throws Exception {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, AUTO_ASSIGN_FLAG);
        Long y = insertSlot(13, 17, List.of());
        Long z = insertSlot(15, 18, List.of());
        Long runId = runRepository.save(ShiftAssignmentRunEntity.builder()
                .scheduleId(scheduleId).strategy(AssignmentStrategyType.GREEDY_V1)
                .status(ShiftAssignmentRunStatus.CONFIRMED).triggeredBy(adminId)
                .slotsTotal(1).slotsFilled(0).build()).getId();
        Long proposal = assignmentRepository.save(ShiftAssignmentEntity.builder()
                .slotId(y).userId(workerId).runId(runId)
                .status(ShiftAssignmentStatus.PROPOSED).assignedBy(adminId).build()).getId();

        List<MockHttpServletResponse> responses = raceBehindParent(
                () -> confirm(runId, proposal), () -> patchAssign(z, workerId));

        assertExactlyOneSucceeds(responses);
        assertThat(assignedOf(y).contains(workerId) && assignedOf(z).contains(workerId))
                .as("Y と Z（重なる）の両方に入っていない").isFalse();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 並行の道具
    // ═════════════════════════════════════════════════════════════════════

    /** 親スケジュールの FOR UPDATE を保持するスレッドの背後に 2 本の要求を並べてから解放し、結果を返す。 */
    private List<MockHttpServletResponse> raceBehindParent(
            Callable<MockHttpServletResponse> one, Callable<MockHttpServletResponse> two) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            Future<?> holder = executor.submit(() -> {
                new TransactionTemplate(txManager).executeWithoutResult(s -> {
                    scheduleRepository.findByIdForUpdate(scheduleId).orElseThrow();
                    locked.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                });
                return null;
            });
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("親ロックを保持").isTrue();
            Future<MockHttpServletResponse> first = executor.submit(one);
            Future<MockHttpServletResponse> second = executor.submit(two);
            Thread.sleep(1500); // 2 本とも親ロック待ちに入るのを待つ
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            return List.of(first.get(60, TimeUnit.SECONDS), second.get(60, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private void assertExactlyOneSucceeds(List<MockHttpServletResponse> responses) throws Exception {
        assertThat(responses.stream().map(MockHttpServletResponse::getStatus).toList())
                .as(responses.get(0).getContentAsString() + " / " + responses.get(1).getContentAsString())
                .containsExactlyInAnyOrder(200, 409);
        for (MockHttpServletResponse response : responses) {
            if (response.getStatus() == 409) {
                JsonNode body = objectMapper.readTree(response.getContentAsString());
                assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
                assertThat(body.at("/error/details/conflicts").size()).isGreaterThanOrEqualTo(1);
            }
        }
    }

    private MockHttpServletResponse patchAssign(Long slotId, Long userId) throws Exception {
        setAuth();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("addUserIds", List.of(userId));
        body.put("removeUserIds", List.of());
        body.put("slotVersion", (int) versionOf(slotId));
        return mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse move(Long source, Long target, Long userId, long vs, long vt) throws Exception {
        setAuth();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetSlotId", target);
        body.put("userId", userId);
        body.put("sourceSlotVersion", vs);
        body.put("targetSlotVersion", vt);
        return mockMvc.perform(post("/api/v1/shifts/slots/{id}/assignments/move", source)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse approveSwap(Long swapId) throws Exception {
        setAuth();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "APPROVE");
        body.put("adminNote", "AC18");
        return mockMvc.perform(post("/api/v1/shifts/swap-requests/{id}/resolve", swapId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse confirm(Long runId, Long assignmentId) throws Exception {
        setAuth();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("assignmentIds", List.of(assignmentId));
        body.put("scheduleVersion", 0);
        return mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    /** 各スレッドで操作者（ADMIN）として認証する。 */
    private void setAuth() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private long versionOf(Long slotId) {
        return jdbcTemplate.queryForObject("SELECT version FROM shift_slots WHERE id = ?", Long.class, slotId);
    }

    private List<Long> assignedOf(Long slotId) {
        String json = jdbcTemplate.queryForObject(
                "SELECT assigned_user_ids FROM shift_slots WHERE id = ?", String.class, slotId);
        return ShiftAssignedUserIds.parse(json);
    }

    private Long insertSlot(int startHour, int endHour, List<Long> assigned) {
        return slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId)
                .slotDate(DAY)
                .startTime(LocalTime.of(startHour, 0))
                .endTime(LocalTime.of(endHour, 0))
                .requiredCount(5)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(assigned))
                .build()).getId();
    }

    private Long insertTeam(String name) {
        jdbcTemplate.update(
                "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (?, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())", name);
        return jdbcTemplate.queryForObject("SELECT id FROM teams WHERE name = ?", Long.class, name);
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbcTemplate, email);
        jdbcTemplate.update(
                "INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, "
                        + "online_visibility, dm_receive_from, encryption_key_version, "
                        + "locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (?, ?, 'AC17', 'テスト', 'AC17 テスト', 'ACTIVE', 1, 1, 1, "
                        + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup());
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email_lookup = ?",
                Long.class, emailColumns.lookup());
    }
}
