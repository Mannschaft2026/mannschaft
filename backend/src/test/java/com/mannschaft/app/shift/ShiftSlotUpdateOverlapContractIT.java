package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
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

/**
 * CMP-261125-2115 AC-12・AC-13 — 枠更新 {@code PATCH /api/v1/shifts/slots/{id}}（E3 割当の置換・E4 日付/時刻の変更）の
 * 重なり判定（試練 / red 先行）。
 *
 * <ul>
 *   <li>AC-12: {@code assignedUserIds} の置換で<b>新しく入る人</b>が重なれば 409。もともといる人だけなら判定しない。
 *       ただし時刻（日付）と割当を同時に変える場合は、<b>変更後に枠にいる全員</b>を<b>変更後の時刻</b>で判定する（陣立て書の修正）</li>
 *   <li>AC-13: 日付・時刻・{@code endsNextDay} を変えて、いま枠にいる誰かが別の枠と重なれば 409＋conflicts で、
 *       枠は変わらない。note だけの更新は判定しない</li>
 *   <li>AC-32: 既存の重なりが残っていても、note のみの更新・重ならない更新は通る</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2115 AC-12/13: 枠更新（E3/E4）の重なり判定 契約テスト")
class ShiftSlotUpdateOverlapContractIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();


    private static final LocalDate DAY = LocalDate.of(2026, 11, 2);
    private static final LocalDate NEXT = LocalDate.of(2026, 11, 3);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftRequestRepository requestRepository;
    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    private Long adminId;
    private Long workerId;
    private Long worker2Id;
    private Long scheduleId;

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamId = insertTeam("AC12 枠更新重なり チーム");
    }

    @BeforeEach
    void setUp() {
        adminId = insertUser("ac12-admin@example.com");
        workerId = insertUser("ac12-worker@example.com");
        worker2Id = insertUser("ac12-worker2@example.com");
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, workerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, worker2Id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title("AC12 枠更新重なり")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 11, 1))
                .endDate(LocalDate.of(2026, 11, 7))
                .status(ShiftScheduleStatus.PUBLISHED)
                .publishedAt(java.time.LocalDateTime.of(2026, 10, 20, 10, 0))
                .createdBy(adminId)
                .build()).getId();
        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-12: 割当の置換（E3）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-12 assignedUserIds の置換で新しく入る人が別の枠と重なれば409 SHIFT_042＋conflicts で、枠は変わらない")
    void AC_12_置換で新しく入る人が重なると409() throws Exception {
        Long s = insertSlot(DAY, 11, 14, false, List.of(workerId));
        Long z = insertSlot(DAY, 9, 12, false, List.of(worker2Id)); // worker2 は 09-12。S(11-14) と部分重なり
        Snapshot before = snapshot(s);

        MockHttpServletResponse response = update(s, Map.of("assignedUserIds", List.of(workerId, worker2Id)));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
        assertThat(body.at("/error/details/conflicts").size()).isEqualTo(1);
        assertThat(body.at("/error/details/conflicts/0/userId").asLong()).isEqualTo(worker2Id);
        assertThat(body.at("/error/details/conflicts/0/slotId").asLong()).isEqualTo(z);
        assertThat(snapshot(s)).as("枠は変わらない（version・割当）").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-12 完全一致の二重割当になる置換も409 SHIFT_042（今は通ってしまう欠陥）")
    void AC_12_完全一致になる置換も409() throws Exception {
        Long s = insertSlot(DAY, 9, 12, false, List.of());
        insertSlot(DAY, 9, 12, false, List.of(workerId));

        MockHttpServletResponse response = update(s, Map.of("assignedUserIds", List.of(workerId)));

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(objectMapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("SHIFT_042");
        assertThat(assignedOf(s)).isEmpty();
    }

    @Test
    @DisplayName("AC-12/32 もともといる人だけの置換は判定しない（既存の重なりが残っていても、重ならない人を足す更新は200）")
    void AC_12_もともといる人は判定しない() throws Exception {
        // 旧仕様で作られた重なり: worker が S と Z の両方に入っている。
        Long s = insertSlot(DAY, 11, 14, false, List.of(workerId));
        insertSlot(DAY, 9, 12, false, List.of(workerId));

        MockHttpServletResponse response = update(s, Map.of("assignedUserIds", List.of(workerId, worker2Id)));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(s)).containsExactly(workerId, worker2Id);
    }

    @Test
    @DisplayName("AC-12 時刻と割当を同時に変えるとき、変更後に枠にいる全員（もともといる人も）を変更後の時刻で判定する")
    void AC_12_時刻と割当の同時変更は全員を変更後の時刻で判定() throws Exception {
        // S は 09-12 に worker。Z は 14-17 に worker。S を 13-15 に変えると、もともといる worker も Z と重なる。
        Long s = insertSlot(DAY, 9, 12, false, List.of(workerId));
        Long z = insertSlot(DAY, 14, 17, false, List.of(workerId));
        Snapshot before = snapshot(s);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("startTime", "13:00");
        body.put("endTime", "15:00");
        body.put("assignedUserIds", List.of(workerId, worker2Id));
        MockHttpServletResponse response = update(s, body);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode parsed = objectMapper.readTree(response.getContentAsString());
        assertThat(parsed.at("/error/code").asText()).isEqualTo("SHIFT_042");
        assertThat(parsed.at("/error/details/conflicts").size()).isEqualTo(1);
        assertThat(parsed.at("/error/details/conflicts/0/userId").asLong()).isEqualTo(workerId);
        assertThat(parsed.at("/error/details/conflicts/0/slotId").asLong()).isEqualTo(z);
        assertThat(snapshot(s)).as("時刻も割当も変わらない").isEqualTo(before);
        assertThat(startTimeOf(s)).isEqualTo(LocalTime.of(9, 0));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-13: 日付・時刻・endsNextDay の変更（E4）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-13 終了時刻を延ばして今いる人が別の枠と重なれば409＋conflicts で、枠は変わらない")
    void AC_13_終了時刻の変更で重なると409() throws Exception {
        Long s = insertSlot(DAY, 9, 12, false, List.of(workerId));
        Long z = insertSlot(DAY, 13, 17, false, List.of(workerId));
        Snapshot before = snapshot(s);

        MockHttpServletResponse response = update(s, Map.of("endTime", "14:00"));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
        assertThat(body.at("/error/details/conflicts/0/userId").asLong()).isEqualTo(workerId);
        assertThat(body.at("/error/details/conflicts/0/slotId").asLong()).isEqualTo(z);
        assertThat(snapshot(s)).isEqualTo(before);
        assertThat(endTimeOf(s)).isEqualTo(LocalTime.of(12, 0));
    }

    @Test
    @DisplayName("AC-13 日付を変えて今いる人が別の枠と重なれば409。枠の日付は変わらない")
    void AC_13_日付の変更で重なると409() throws Exception {
        Long s = insertSlot(DAY, 9, 12, false, List.of(workerId));
        insertSlot(NEXT, 10, 13, false, List.of(workerId));
        // 枠指定の希望（日付の変更が通れば、枠と同じ TX で slot_date が移動先の日へ動く）
        Long request = requestRepository.saveAndFlush(ShiftRequestEntity.builder()
                .scheduleId(scheduleId).slotId(s).slotDate(DAY).userId(worker2Id)
                .preference(ShiftPreference.PREFERRED).note("AC13 移動前の希望").build()).getId();
        Snapshot before = snapshot(s);

        MockHttpServletResponse response = update(s, Map.of("slotDate", NEXT.toString()));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        assertThat(objectMapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("SHIFT_042");
        assertThat(snapshot(s)).isEqualTo(before);
        assertThat(slotDateOf(s)).isEqualTo(DAY);
        em.flush();
        em.clear();
        assertThat(requestRepository.findById(request).orElseThrow().getSlotDate())
                .as("拒否したら希望も動かない（何も保存しない）").isEqualTo(DAY);
    }

    @Test
    @DisplayName("AC-13 endsNextDay を変えて（日またぎにして）翌日の枠と重なれば409")
    void AC_13_endsNextDayの変更で重なると409() throws Exception {
        Long s = insertSlot(DAY, 20, 23, false, List.of(workerId));
        insertSlot(NEXT, 1, 5, false, List.of(workerId));
        Snapshot before = snapshot(s);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("endTime", "02:00");
        body.put("endsNextDay", true);
        MockHttpServletResponse response = update(s, body);

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        assertThat(objectMapper.readTree(response.getContentAsString()).at("/error/code").asText())
                .isEqualTo("SHIFT_042");
        assertThat(snapshot(s)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-13 重ならない時刻変更は200で保存される（接するだけは重ならない）")
    void AC_13_重ならない時刻変更は200() throws Exception {
        Long s = insertSlot(DAY, 9, 12, false, List.of(workerId));
        insertSlot(DAY, 13, 17, false, List.of(workerId));

        MockHttpServletResponse response = update(s, Map.of("endTime", "13:00"));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(endTimeOf(s)).isEqualTo(LocalTime.of(13, 0));
    }

    @Test
    @DisplayName("AC-13/32 note だけの更新は判定しない（既存の重なりが残っていても200）")
    void AC_13_noteだけの更新は判定しない() throws Exception {
        Long s = insertSlot(DAY, 11, 14, false, List.of(workerId));
        insertSlot(DAY, 9, 12, false, List.of(workerId)); // 旧仕様の重なり

        MockHttpServletResponse response = update(s, Map.of("note", "メモだけ変える"));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
    }

    @Test
    @DisplayName("AC-13 割当のいない枠の時刻変更は、他の枠と重なっていても200（判定対象の人がいない）")
    void AC_13_割当のいない枠は判定対象がいない() throws Exception {
        Long s = insertSlot(DAY, 9, 12, false, List.of());
        insertSlot(DAY, 13, 17, false, List.of(workerId));

        MockHttpServletResponse response = update(s, Map.of("endTime", "14:00"));

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private record Snapshot(List<Long> assigned, long version, LocalDate date, LocalTime start, LocalTime end) { }

    private Snapshot snapshot(Long slotId) {
        return new Snapshot(assignedOf(slotId), versionOf(slotId), slotDateOf(slotId),
                startTimeOf(slotId), endTimeOf(slotId));
    }

    private MockHttpServletResponse update(Long slotId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(patch("/api/v1/shifts/slots/{id}", slotId)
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
        return ShiftAssignedUserIds.parse(reload(slotId).getAssignedUserIds());
    }

    private LocalDate slotDateOf(Long slotId) {
        return reload(slotId).getSlotDate();
    }

    private LocalTime startTimeOf(Long slotId) {
        return reload(slotId).getStartTime();
    }

    private LocalTime endTimeOf(Long slotId) {
        return reload(slotId).getEndTime();
    }

    private ShiftSlotEntity reload(Long slotId) {
        em.flush();
        em.clear();
        return slotRepository.findById(slotId).orElseThrow();
    }

    private Long insertSlot(LocalDate date, int startHour, int endHour, boolean endsNextDay, List<Long> assigned) {
        Long id = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleId)
                .slotDate(date)
                .startTime(LocalTime.of(startHour, 0))
                .endTime(LocalTime.of(endHour, 0))
                .endsNextDay(endsNextDay)
                .requiredCount(5)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(new ArrayList<>(assigned)))
                .build()).getId();
        em.flush();
        return id;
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
                                + "VALUES (:email, :emailLookup, 'AC12', 'テスト', 'AC12 テスト', 'ACTIVE', 1, 1, 1, "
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
