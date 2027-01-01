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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.context.transaction.AfterTransaction;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * シフト割当の重なり判定 契約テスト（試練 / red 先行）。
 *
 * <p>設計 F03.5 §11.3.5 の AC-3-07〜09 を、<b>CMP-261125-2115（2026-12-02 御裁可）で反転</b>して固定する。
 * 金型は同ドメインの {@code ShiftSlotScopeContractIT}（{@code PATCH /shifts/slots/{slotId}/assignments} を叩く既存 IT）。</p>
 *
 * <p><b>固定する契約（新）</b>: 同じシフト表の中で、時間が重なる同一メンバーの割当は<b>部分重なりでも 409
 * {@code SHIFT_042}</b>（旧: 警告に留めて 200）。本文は {@code error.details.conflicts[]}
 * （userId, slotId, slotDate, startTime, endTime, endsNextDay）で重なる相手の枠を返す。
 * 別のシフト表・別チームとは突き合わせない（R1）。</p>
 *
 * <p>対応 AC: AC-1〜10・19・20・31・32・33（E1 差分割当 PATCH）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("シフト割当の重なり判定 契約テスト（AC-3群・CMP-261125-2115 AC-1〜10/19/20/31〜33 IT）")
class ShiftAssignmentOverlapContractIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();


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

    private static final LocalDate SLOT_DATE = LocalDate.of(2026, 3, 2);
    private static final LocalDate NEXT_DATE = LocalDate.of(2026, 3, 3);

    private Long teamId;
    private Long otherTeamId;
    private Long adminId;
    private Long memberOnlyId;
    private Long workerId;
    private Long worker2Id;
    private Long outsiderId;
    private Long scheduleId;

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamId = insertTeam("重なり判定 チーム");
        otherTeamId = insertTeam("重なり判定 別チーム");
    }

    @BeforeEach
    void setUp() {
        adminId = insertUser("overlap-admin@example.com");
        memberOnlyId = insertUser("overlap-member@example.com");
        workerId = insertUser("overlap-worker@example.com");
        worker2Id = insertUser("overlap-worker2@example.com");
        outsiderId = insertUser("overlap-outsider@example.com");

        // checkAdminOrAbove（user_roles）と isMember（memberships）は別系統のため ADMIN には両方張る。
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, memberOnlyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, workerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, worker2Id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        // outsiderId はどこにも所属させない。

        scheduleId = insertSchedule(teamId, ShiftScheduleStatus.PUBLISHED);

        em.flush();
        em.clear();
        setAuth(adminId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 拒否の本体（AC-1〜6）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-3-07 / AC-1 部分重なりは409 SHIFT_042で、conflictsに相手の枠が入り、対象の枠は変わらない（旧: 200＋警告の反転）")
    void AC_3_07_部分重なりは409でconflictsを返す() throws Exception {
        Long baseSlotId = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        Long overlappingSlotId = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        assign(baseSlotId, workerId).andExpectStatus(200);
        Snapshot before = snapshot(overlappingSlotId);

        MockHttpServletResponse response = assign(overlappingSlotId, workerId).response();

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(409);
        JsonNode body = json(response);
        assertThat(body.at("/error/code").asText()).isEqualTo("SHIFT_042");
        JsonNode conflicts = body.at("/error/details/conflicts");
        assertThat(conflicts.size()).isEqualTo(1);
        assertConflict(conflicts.get(0), workerId, baseSlotId, SLOT_DATE, "09:00", "12:00", false);
        assertThat(snapshot(overlappingSlotId)).as("S の割当・version・履歴行はそのまま").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-3-08 / AC-2 完全一致（同一日・同一開始・同一終了・同一人物）の割当は409で、conflictsに相手の枠が入る")
    void AC_3_08_完全一致の割当は409() throws Exception {
        Long baseSlotId = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        Long identicalSlotId = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        assign(baseSlotId, workerId).andExpectStatus(200);

        MockHttpServletResponse response = assign(identicalSlotId, workerId).response();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_042");
        JsonNode conflicts = json(response).at("/error/details/conflicts");
        assertThat(conflicts.size()).isEqualTo(1);
        assertConflict(conflicts.get(0), workerId, baseSlotId, SLOT_DATE, "09:00", "12:00", false);
    }

    @Test
    @DisplayName("AC-3 包含（09:00-18:00 と 12:00-13:00）は409")
    void AC_3_包含は409() throws Exception {
        Long wide = insertSlot(LocalTime.of(9, 0), LocalTime.of(18, 0));
        Long narrow = insertSlot(LocalTime.of(12, 0), LocalTime.of(13, 0));
        assign(wide, workerId).andExpectStatus(200);

        MockHttpServletResponse response = assign(narrow, workerId).response();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_042");
        assertThat(json(response).at("/error/details/conflicts/0/slotId").asLong()).isEqualTo(wide);
    }

    @Test
    @DisplayName("AC-3-09 同日の重ならない2本（12:00-15:00 と 16:00-20:00）への割当は警告が1件も出ない")
    void AC_3_09_重ならない2本は警告ゼロ() throws Exception {
        Long noonSlotId = insertSlot(LocalTime.of(12, 0), LocalTime.of(15, 0));
        Long eveningSlotId = insertSlot(LocalTime.of(16, 0), LocalTime.of(20, 0));

        assertWarningsEmptyArray(assign(noonSlotId, workerId).response());
        assertWarningsEmptyArray(assign(eveningSlotId, workerId).response());
    }

    @Test
    @DisplayName("AC-4 端点が接するだけ（09:00-12:00 と 12:00-15:00）は200で、warningsは空配列")
    void AC_4_端点が接するだけは200() throws Exception {
        Long first = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        Long second = insertSlot(LocalTime.of(12, 0), LocalTime.of(15, 0));
        assign(first, workerId).andExpectStatus(200);

        assertWarningsEmptyArray(assign(second, workerId).response());
    }

    @Test
    @DisplayName("AC-5 日またぎ: 22:00-翌02:00 と翌日 01:00-05:00 は409（endsNextDay=true で conflicts に載る）")
    void AC_5_日またぎは翌日の重なる枠と409() throws Exception {
        Long night = insertSlot(SLOT_DATE, LocalTime.of(22, 0), LocalTime.of(2, 0), true);
        Long nextDay = insertSlot(NEXT_DATE, LocalTime.of(1, 0), LocalTime.of(5, 0), false);
        assign(night, workerId).andExpectStatus(200);

        MockHttpServletResponse response = assign(nextDay, workerId).response();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_042");
        assertConflict(json(response).at("/error/details/conflicts/0"),
                workerId, night, SLOT_DATE, "22:00", "02:00", true);
    }

    @Test
    @DisplayName("AC-5 日またぎ: 22:00-翌02:00 と翌日 02:00-05:00 は200（終了時刻に接するだけ）")
    void AC_5_日またぎの終了に接する翌日の枠は200() throws Exception {
        Long night = insertSlot(SLOT_DATE, LocalTime.of(22, 0), LocalTime.of(2, 0), true);
        Long nextDay = insertSlot(NEXT_DATE, LocalTime.of(2, 0), LocalTime.of(5, 0), false);
        assign(night, workerId).andExpectStatus(200);

        assertWarningsEmptyArray(assign(nextDay, workerId).response());
    }

    @Test
    @DisplayName("AC-6 別の日の同じ時刻は200")
    void AC_6_別日の同じ時刻は200() throws Exception {
        Long day1 = insertSlot(SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false);
        Long day2 = insertSlot(NEXT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false);
        assign(day1, workerId).andExpectStatus(200);

        assertWarningsEmptyArray(assign(day2, workerId).response());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 冪等・解除・複数人（AC-7〜9）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7 すでに入っている枠への再割当は200の冪等で、409にならず履歴行も二重にならない（今の挙動の固定）")
    void AC_7_同じ枠への再割当は冪等な200() throws Exception {
        Long slotId = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        assign(slotId, workerId).andExpectStatus(200);
        long historyBefore = historyRows(slotId);
        List<Long> assignedBefore = assignedOf(slotId);

        MockHttpServletResponse response = assign(slotId, workerId).response();

        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(assignedOf(slotId)).isEqualTo(assignedBefore);
        assertThat(historyRows(slotId)).as("履歴行は二重にならない").isEqualTo(historyBefore);
    }

    @Test
    @DisplayName("AC-8 重なる枠 X から外した後は、重なっていた S へ割当できる（200）")
    void AC_8_解除してから再割当できる() throws Exception {
        Long x = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        assign(x, workerId).andExpectStatus(200);
        assertThat(assign(s, workerId).response().getStatus()).isEqualTo(409);

        remove(x, workerId).andExpectStatus(200);

        assertWarningsEmptyArray(assign(s, workerId).response());
        assertThat(assignedOf(s)).containsExactly(workerId);
        assertThat(assignedOf(x)).isEmpty();
    }

    @Test
    @DisplayName("AC-9 1回のPATCHで2人を追加し1人だけ重なる場合は409で、どちらも保存されず、conflictsにはその1人分だけが入る")
    void AC_9_2人追加で1人だけ重なると両方とも保存されない() throws Exception {
        Long x = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        assign(x, workerId).andExpectStatus(200);
        Snapshot before = snapshot(s);

        MockHttpServletResponse response = assign(s, workerId, worker2Id).response();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_042");
        JsonNode conflicts = json(response).at("/error/details/conflicts");
        assertThat(conflicts.size()).isEqualTo(1);
        assertThat(conflicts.get(0).path("userId").asLong()).isEqualTo(workerId);
        assertThat(snapshot(s)).as("worker2 も保存されない").isEqualTo(before);
        assertThat(assignedOf(s)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定範囲は同じシフト表のみ（AC-10・AC-33）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-10 別のシフト表（同チームの DRAFT・PUBLISHED）や別チームに重なる割当があっても200（突き合わせない）")
    void AC_10_別シフト表と別チームは突き合わせない() throws Exception {
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        Long draftSchedule = insertSchedule(teamId, ShiftScheduleStatus.DRAFT);
        Long publishedSchedule = insertSchedule(teamId, ShiftScheduleStatus.PUBLISHED);
        Long otherTeamSchedule = insertSchedule(otherTeamId, ShiftScheduleStatus.PUBLISHED);
        insertSlot(draftSchedule, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));
        insertSlot(publishedSchedule, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));
        insertSlot(otherTeamSchedule, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));

        assertWarningsEmptyArray(assign(s, workerId).response());
        assertThat(assignedOf(s)).containsExactly(workerId);
    }

    @Test
    @DisplayName("AC-10 同じシフト表の枠と別シフト表の枠の両方に重なるとき、409のconflictsには同じシフト表の枠だけが入る")
    void AC_10_conflictsに別シフト表の枠は入らない() throws Exception {
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        Long sameSchedule = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0),
                false, List.of(workerId));
        Long otherSchedule = insertSchedule(teamId, ShiftScheduleStatus.PUBLISHED);
        Long foreign = insertSlot(otherSchedule, SLOT_DATE, LocalTime.of(10, 0), LocalTime.of(13, 0),
                false, List.of(workerId));

        MockHttpServletResponse response = assign(s, workerId).response();

        assertThat(response.getStatus()).isEqualTo(409);
        JsonNode conflicts = json(response).at("/error/details/conflicts");
        assertThat(slotIds(conflicts)).containsExactly(sameSchedule).doesNotContain(foreign);
    }

    @Test
    @DisplayName("AC-33 論理削除済みの枠と重なっても200で、conflictsにも入れない（生きている枠だけが入る）")
    void AC_33_論理削除済みの枠は突き合わせない() throws Exception {
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        Long deleted = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0),
                false, List.of(workerId));
        softDelete(deleted);

        assertWarningsEmptyArray(assign(s, workerId).response());

        // 生きている重なる枠が別にあれば 409。conflicts は生きている枠だけ。
        Long s2 = insertSlot(LocalTime.of(10, 0), LocalTime.of(11, 30));
        MockHttpServletResponse response = assign(s2, workerId).response();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(slotIds(json(response).at("/error/details/conflicts"))).containsExactly(s).doesNotContain(deleted);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 応答の形（AC-19・AC-20）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-19 409の本文は error.code/message/fieldErrors/details.conflicts の形で、conflictsはslotId昇順・重複なし・項目は定められた6つだけ")
    void AC_19_409の本文の形() throws Exception {
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        Long x1 = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));
        Long x2 = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(13, 0), LocalTime.of(15, 0), false, List.of(workerId));

        MockHttpServletResponse response = assign(s, workerId).response();

        assertThat(response.getStatus()).isEqualTo(409);
        JsonNode error = json(response).path("error");
        assertThat(error.path("code").asText()).isEqualTo("SHIFT_042");
        assertThat(error.path("message").asText()).isNotBlank();
        assertThat(error.path("fieldErrors").isArray()).isTrue();
        assertThat(error.path("fieldErrors").size()).isZero();
        JsonNode conflicts = error.at("/details/conflicts");
        assertThat(conflicts.isArray()).isTrue();
        assertThat(slotIds(conflicts)).containsExactly(x1, x2).isSorted().doesNotHaveDuplicates();
        for (JsonNode conflict : conflicts) {
            List<String> names = new ArrayList<>();
            conflict.fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactlyInAnyOrder(
                    "userId", "slotId", "slotDate", "startTime", "endTime", "endsNextDay");
        }
        assertThat(response.getContentAsString()).as("LocalDateTime 型の項目を持たない").doesNotContain("T09:", "T11:");
    }

    @Test
    @DisplayName("AC-20 成功の応答の warnings は常に空配列（項目は残す）。追加・解除のどちらでも")
    void AC_20_成功の応答のwarningsは常に空配列() throws Exception {
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));

        assertWarningsEmptyArray(assign(s, workerId).response());
        assertWarningsEmptyArray(remove(s, workerId).response());
    }

    // ═════════════════════════════════════════════════════════════════════
    // エラー順序（AC-31）: 404/403 → 在籍 → OPTIMISTIC_LOCK_CONFLICT → SLOT_ASSIGNMENT_EXCEEDED → SHIFT_042
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-31 不在の枠は、重なりがあっても404 SHIFT_002")
    void AC_31_不在の枠は404() throws Exception {
        MockHttpServletResponse response = patchAssignments(999_999_999L, List.of(workerId), List.of(), 0).response();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_002");
    }

    @Test
    @DisplayName("AC-31 一般メンバー（非管理者）は、重なりがあっても403 COMMON_002で何も保存しない")
    void AC_31_非管理者は403() throws Exception {
        Long x = insertSlot(LocalTime.of(9, 0), LocalTime.of(12, 0));
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        assign(x, workerId).andExpectStatus(200);
        Snapshot before = snapshot(s);
        setAuth(memberOnlyId);

        MockHttpServletResponse response = assign(s, workerId).response();

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("COMMON_002");
        assertThat(snapshot(s)).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-31 在籍していない人の追加は、重なりがあっても400 SHIFT_049（SHIFT_042より先）")
    void AC_31_在籍確認はSHIFT_042より先() throws Exception {
        Long x = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(outsiderId));
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        Snapshot before = snapshot(s);

        MockHttpServletResponse response = assign(s, outsiderId).response();

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_049");
        assertThat(snapshot(s)).isEqualTo(before);
        assertThat(x).isNotNull();
    }

    @Test
    @DisplayName("AC-31 古いversionは、重なりがあっても409 SHIFT_018（SHIFT_042より先）")
    void AC_31_version不一致はSHIFT_042より先() throws Exception {
        Long x = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));
        Long s = insertSlot(LocalTime.of(11, 0), LocalTime.of(14, 0));
        Snapshot before = snapshot(s);

        MockHttpServletResponse response =
                patchAssignments(s, List.of(workerId), List.of(), (int) versionOf(s) + 5).response();

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_018");
        assertThat(snapshot(s)).isEqualTo(before);
        assertThat(x).isNotNull();
    }

    @Test
    @DisplayName("AC-31 必要人数の超過は、重なりがあっても SHIFT_017（SHIFT_042より先）")
    void AC_31_必要人数超過はSHIFT_042より先() throws Exception {
        Long x = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));
        Long full = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(11, 0), LocalTime.of(14, 0), false,
                List.of(worker2Id), 1);
        Snapshot before = snapshot(full);

        MockHttpServletResponse response = assign(full, workerId).response();

        assertThat(json(response).at("/error/code").asText()).isEqualTo("SHIFT_017");
        assertThat(snapshot(full)).isEqualTo(before);
        assertThat(x).isNotNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 既存の重なりが残っていても止めない（AC-32）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-32 既存の重なりが残っていても、解除・noteのみの更新・別の人の追加は通る（200）")
    void AC_32_既存の重なりが残っていても止めない() throws Exception {
        // 旧仕様の下で作られた重なり（worker が X と Y の両方に入っている）を直接投入する。
        Long x = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(9, 0), LocalTime.of(12, 0), false, List.of(workerId));
        Long y = insertSlot(scheduleId, SLOT_DATE, LocalTime.of(11, 0), LocalTime.of(14, 0), false, List.of(workerId));

        // 別の人の追加（worker2 は重ならない）
        assertWarningsEmptyArray(assign(x, worker2Id).response());
        // note のみの更新
        MockHttpServletResponse noteOnly = mockMvc.perform(patch("/api/v1/shifts/slots/{id}", y)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("note", "既存の重なりがあっても更新できる"))))
                .andReturn().getResponse();
        assertThat(noteOnly.getStatus()).as(noteOnly.getContentAsString()).isEqualTo(200);
        // 解除
        assertWarningsEmptyArray(remove(y, workerId).response());
        assertThat(assignedOf(y)).isEmpty();
        assertThat(assignedOf(x)).containsExactly(workerId, worker2Id);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** MockMvc の結果を保持し、status 検査を連鎖できるようにする薄い入れ物。 */
    private record Result(MockHttpServletResponse response) {
        Result andExpectStatus(int expected) {
            assertThat(response.getStatus()).as(contentOf(response)).isEqualTo(expected);
            return this;
        }
    }

    private static String contentOf(MockHttpServletResponse response) {
        try {
            return response.getContentAsString();
        } catch (Exception e) {
            return "(unreadable)";
        }
    }

    private Result assign(Long slotId, Long... userIds) throws Exception {
        return patchAssignments(slotId, List.of(userIds), List.of(), (int) versionOf(slotId));
    }

    private Result remove(Long slotId, Long... userIds) throws Exception {
        return patchAssignments(slotId, List.of(), List.of(userIds), (int) versionOf(slotId));
    }

    private Result patchAssignments(Long slotId, List<Long> add, List<Long> remove, int version) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("addUserIds", add);
        body.put("removeUserIds", remove);
        body.put("slotVersion", version);
        return new Result(mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn().getResponse());
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString());
    }

    private void assertWarningsEmptyArray(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        JsonNode warnings = json(response).at("/data/warnings");
        assertThat(warnings.isArray()).as("warnings は項目を残した空配列: " + response.getContentAsString()).isTrue();
        assertThat(warnings.size()).isZero();
    }

    private static void assertConflict(JsonNode conflict, Long userId, Long slotId, LocalDate date,
                                       String start, String end, boolean endsNextDay) {
        assertThat(conflict.path("userId").asLong()).isEqualTo(userId);
        assertThat(conflict.path("slotId").asLong()).isEqualTo(slotId);
        assertThat(conflict.path("slotDate").asText()).isEqualTo(date.toString());
        assertThat(conflict.path("startTime").asText()).startsWith(start);
        assertThat(conflict.path("endTime").asText()).startsWith(end);
        assertThat(conflict.path("endsNextDay").asBoolean()).isEqualTo(endsNextDay);
    }

    private static List<Long> slotIds(JsonNode conflicts) {
        List<Long> ids = new ArrayList<>();
        Iterator<JsonNode> it = conflicts.elements();
        while (it.hasNext()) {
            ids.add(it.next().path("slotId").asLong());
        }
        return ids;
    }

    private record Snapshot(List<Long> assigned, long version, long historyRows) { }

    private Snapshot snapshot(Long slotId) {
        return new Snapshot(assignedOf(slotId), versionOf(slotId), historyRows(slotId));
    }

    private long historyRows(Long slotId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM shift_assignments WHERE slot_id = :id")
                .setParameter("id", slotId).getSingleResult()).longValue();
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

    private void softDelete(Long slotId) {
        em.flush();
        em.createNativeQuery("UPDATE shift_slots SET deleted_at = UTC_TIMESTAMP() WHERE id = :id")
                .setParameter("id", slotId).executeUpdate();
        em.clear();
    }

    private Long insertSlot(LocalTime startTime, LocalTime endTime) {
        return insertSlot(SLOT_DATE, startTime, endTime, false);
    }

    private Long insertSlot(LocalDate date, LocalTime startTime, LocalTime endTime, boolean endsNextDay) {
        return insertSlot(scheduleId, date, startTime, endTime, endsNextDay, List.of());
    }

    private Long insertSlot(Long schedule, LocalDate date, LocalTime startTime, LocalTime endTime,
                            boolean endsNextDay, List<Long> assigned) {
        return insertSlot(schedule, date, startTime, endTime, endsNextDay, assigned, 5);
    }

    private Long insertSlot(Long schedule, LocalDate date, LocalTime startTime, LocalTime endTime,
                            boolean endsNextDay, List<Long> assigned, int requiredCount) {
        ShiftSlotEntity slot = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(schedule)
                .slotDate(date)
                .startTime(startTime)
                .endTime(endTime)
                .endsNextDay(endsNextDay)
                .requiredCount(requiredCount)
                .assignedUserIds(assigned.isEmpty() ? null : ShiftAssignedUserIds.serialize(assigned))
                .build());
        em.flush();
        return slot.getId();
    }

    private Long insertSchedule(Long team, ShiftScheduleStatus status) {
        ShiftScheduleEntity schedule = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(team)
                .title("重なり判定テスト用スケジュール")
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
                                + "VALUES (:email, :emailLookup, '重なり', 'テスト', '重なり テスト', 'ACTIVE', "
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
