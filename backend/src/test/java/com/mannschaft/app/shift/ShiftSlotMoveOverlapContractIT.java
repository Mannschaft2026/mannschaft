package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261125-2115 AC-11 — 枠間移動（E2 {@code POST /slots/{id}/assignments/move}）の重なり判定（試練 / red 先行）。
 *
 * <p>移動先が当該メンバーの<b>移動元以外</b>の枠と重なれば 409 {@code SHIFT_042}＋conflicts で、<b>両方の枠が変わらない</b>。
 * 移動元とだけ重なる場合は（外す当人なので）200。部分重なりも拒否になる（旧: 完全一致だけ 409）。
 * エラー順序（AC-31）も E2 で固定する: version 不一致（SHIFT_018）→ 満員（SHIFT_017）→ SHIFT_042。</p>
 *
 * <p>金型: {@code ShiftSlotVersionAndMoveContractIT}（移動 API の既存契約）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2115 AC-11: 枠間移動の重なり判定（E2）契約テスト")
class ShiftSlotMoveOverlapContractIT extends AbstractMySqlIntegrationTest {

    private static final String MOVE = "/api/v1/shifts/slots/{slotId}/assignments/move";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 2);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long workerId;
    private Long scheduleId;

    @BeforeEach
    void setUp() {
        teamId = insertTeam("AC11 移動重なり チーム");
        adminId = insertUser("ac11-admin@example.com");
        workerId = insertUser("ac11-worker@example.com");
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, workerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title("AC11 移動重なり")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 11, 1))
                .endDate(LocalDate.of(2026, 11, 7))
                .status(ShiftScheduleStatus.ADJUSTING)
                .requestDeadline(LocalDateTime.of(2099, 1, 1, 0, 0))
                .createdBy(adminId)
                .build()).getId();
        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
    }

    @Test
    @DisplayName("AC-11 移動先が worker の別の枠（移動元以外）と重なれば409 SHIFT_042＋conflicts で、移動元・移動先・第三の枠が変わらない")
    void AC_11_移動先が第三の枠と重なると409で不変() throws Exception {
        Long source = insertSlot(9, 12, 2, List.of(workerId));
        Long target = insertSlot(13, 17, 1, List.of());
        Long third = insertSlot(15, 18, 1, List.of(workerId)); // target(13-17) と部分重なり
        Snapshot before = snapshot(source, target, third);

        MockHttpServletResponse response = move(source, target, workerId, versionOf(source), versionOf(target));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
        JsonNode conflicts = body.at("/error/details/conflicts");
        assertThat(conflicts.size()).isEqualTo(1);
        assertThat(conflicts.get(0).path("userId").asLong()).isEqualTo(workerId);
        assertThat(conflicts.get(0).path("slotId").asLong()).isEqualTo(third);
        assertThat(conflicts.get(0).path("slotDate").asText()).isEqualTo(DAY.toString());
        assertThat(conflicts.get(0).path("startTime").asText()).startsWith("15:00");
        assertThat(conflicts.get(0).path("endTime").asText()).startsWith("18:00");
        assertThat(conflicts.get(0).path("endsNextDay").asBoolean()).isFalse();
        assertThat(snapshot(source, target, third)).as("両方の枠（と第三の枠）は変わらない").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-11 移動先が移動元とだけ重なる場合は200（外す当人なので突き合わせない）")
    void AC_11_移動元とだけ重なる移動は200() throws Exception {
        Long source = insertSlot(9, 12, 2, List.of(workerId));
        Long target = insertSlot(11, 14, 1, List.of()); // source(9-12) と部分重なり

        MockHttpServletResponse response = move(source, target, workerId, versionOf(source), versionOf(target));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(objectMapper.readTree(response.getContentAsString()).at("/data/target/warnings").size()).isZero();
        assertThat(assignedOf(source)).isEmpty();
        assertThat(assignedOf(target)).containsExactly(workerId);
    }

    @Test
    @DisplayName("AC-11 移動先が第三の枠と端点で接するだけなら200")
    void AC_11_第三の枠に接するだけなら200() throws Exception {
        Long source = insertSlot(9, 12, 2, List.of(workerId));
        Long target = insertSlot(13, 17, 1, List.of());
        insertSlot(17, 20, 1, List.of(workerId)); // target(13-17) に接するだけ

        MockHttpServletResponse response = move(source, target, workerId, versionOf(source), versionOf(target));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(target)).containsExactly(workerId);
    }

    @Test
    @DisplayName("AC-31 E2: 古いversionは重なりがあっても409 SHIFT_018（SHIFT_042より先）で不変")
    void AC_31_version不一致はSHIFT_042より先() throws Exception {
        Long source = insertSlot(9, 12, 2, List.of(workerId));
        Long target = insertSlot(13, 17, 1, List.of());
        Long third = insertSlot(15, 18, 1, List.of(workerId));
        Snapshot before = snapshot(source, target, third);

        MockHttpServletResponse response = move(source, target, workerId, versionOf(source) + 5, versionOf(target));

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(response.getContentAsString()).at("/error/code").asText()).isEqualTo("SHIFT_018");
        assertThat(snapshot(source, target, third)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-31 E2: 移動先が満員なら重なりがあっても SHIFT_017（SHIFT_042より先）で不変")
    void AC_31_満員はSHIFT_042より先() throws Exception {
        Long source = insertSlot(9, 12, 2, List.of(workerId));
        Long otherWorker = insertUser("ac11-other@example.com");
        Long target = insertSlot(13, 17, 1, List.of(otherWorker)); // 満員
        Long third = insertSlot(15, 18, 1, List.of(workerId));
        Snapshot before = snapshot(source, target, third);

        MockHttpServletResponse response = move(source, target, workerId, versionOf(source), versionOf(target));

        assertThat(objectMapper.readTree(response.getContentAsString()).at("/error/code").asText()).isEqualTo("SHIFT_017");
        assertThat(snapshot(source, target, third)).isEqualTo(before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private record Snapshot(List<List<Long>> assigned, List<Long> versions) { }

    private Snapshot snapshot(Long... slotIds) {
        List<List<Long>> assigned = new java.util.ArrayList<>();
        List<Long> versions = new java.util.ArrayList<>();
        for (Long id : slotIds) {
            assigned.add(assignedOf(id));
            versions.add(versionOf(id));
        }
        return new Snapshot(assigned, versions);
    }

    private MockHttpServletResponse move(Long source, Long target, Long user, long sourceVersion, long targetVersion)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetSlotId", target);
        body.put("userId", user);
        body.put("sourceSlotVersion", sourceVersion);
        body.put("targetSlotVersion", targetVersion);
        return mockMvc.perform(post(MOVE, source)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private long versionOf(Long slotId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT version FROM shift_slots WHERE id = :id")
                .setParameter("id", slotId).getSingleResult()).longValue();
    }

    private List<Long> assignedOf(Long slotId) {
        em.flush();
        em.clear();
        return ShiftAssignedUserIds.parse(slotRepository.findById(slotId).orElseThrow().getAssignedUserIds());
    }

    private Long insertSlot(int startHour, int endHour, int required, List<Long> assigned) {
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

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'AC11', 'テスト', 'AC11 テスト', 'ACTIVE', 1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup()).executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
