package com.mannschaft.app.shift;

import com.mannschaft.app.shift.ShiftAssignmentOverlapException.Conflict;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.service.ShiftAssignmentOverlapLedger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ShiftAssignmentOverlapLedger} の単体テスト（試練 / red 先行。CMP-261125-2115）。
 *
 * <p>AC-2〜6・9・19・23・33 の区間規則と、台帳の進め方（提案どうしの逐次検出）を固定する。
 * すべて同じシフト表の中の話（マスター裁定 R1）。台帳は DB に触らない。</p>
 */
@DisplayName("CMP-261125-2115 割当の重なり台帳（UT）")
class ShiftAssignmentOverlapLedgerTest {

    private static final LocalDate DAY1 = LocalDate.of(2026, 3, 2);
    private static final LocalDate DAY2 = LocalDate.of(2026, 3, 3);
    private static final Long U = 101L;
    private static final Long V = 102L;

    // ═════════════════════════════════════════════════════════════════════
    // 区間規則（AC-2〜6）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("区間規則")
    class IntervalRules {

        @Test
        @DisplayName("AC-2 完全一致は重なりとして conflicts に相手の枠が入る")
        void AC_2_完全一致は衝突() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 9, 12, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            List<Conflict> conflicts = ledger.conflicts(target, List.of(U), List.of());

            assertThat(conflicts).containsExactly(
                    new Conflict(U, 1L, DAY1, LocalTime.of(9, 0), LocalTime.of(12, 0), false));
        }

        @Test
        @DisplayName("AC-1/AC-6相当 部分重なり（09-12 と 11-14）は衝突")
        void AC_1_部分重なりは衝突() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of()))
                    .extracting(Conflict::slotId).containsExactly(1L);
        }

        @Test
        @DisplayName("AC-3 包含（09-18 と 12-13）は衝突")
        void AC_3_包含は衝突() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 18, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 12, 13, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of()))
                    .extracting(Conflict::slotId).containsExactly(1L);
        }

        @Test
        @DisplayName("AC-4 端点が接するだけ（09-12 と 12-15）は衝突しない（半開区間）")
        void AC_4_隣接は衝突しない() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 12, 15, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of())).isEmpty();
        }

        @Test
        @DisplayName("AC-5 日またぎ 22:00-翌02:00 と翌日 01:00-05:00 は衝突")
        void AC_5_日またぎと翌日の枠は衝突() {
            ShiftSlotEntity night = slot(1L, DAY1, 22, 2, true, U);
            ShiftSlotEntity nextDay = slot(2L, DAY2, 1, 5, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(night, nextDay));

            assertThat(ledger.conflicts(nextDay, List.of(U), List.of()))
                    .extracting(Conflict::slotId).containsExactly(1L);
        }

        @Test
        @DisplayName("AC-5 日またぎ 22:00-翌02:00 と翌日 02:00-05:00 は衝突しない")
        void AC_5_日またぎの終了時刻に接する翌日の枠は衝突しない() {
            ShiftSlotEntity night = slot(1L, DAY1, 22, 2, true, U);
            ShiftSlotEntity nextDay = slot(2L, DAY2, 2, 5, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(night, nextDay));

            assertThat(ledger.conflicts(nextDay, List.of(U), List.of())).isEmpty();
        }

        @Test
        @DisplayName("AC-5 日またぎの conflicts は endsNextDay=true を保ったまま返す")
        void AC_5_conflictsはendsNextDayを保つ() {
            ShiftSlotEntity night = slot(1L, DAY1, 22, 2, true, U);
            ShiftSlotEntity nextDay = slot(2L, DAY2, 1, 5, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(night, nextDay));

            assertThat(ledger.conflicts(nextDay, List.of(U), List.of())).containsExactly(
                    new Conflict(U, 1L, DAY1, LocalTime.of(22, 0), LocalTime.of(2, 0), true));
        }

        @Test
        @DisplayName("AC-6 別の日の同じ時刻は衝突しない")
        void AC_6_別日の同一時刻は衝突しない() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY2, 9, 12, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of())).isEmpty();
        }

        @Test
        @DisplayName("別のメンバーの割当とは重ならない（同じ人物の割当だけを見る）")
        void 別メンバーの割当は衝突しない() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, V);
            ShiftSlotEntity target = slot(2L, DAY1, 9, 12, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of())).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定対象の枠・除外
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("判定対象の枠と除外")
    class Scope {

        @Test
        @DisplayName("判定中の枠自身は突き合わせない（同じ枠への再割当は冪等な 200 のため）")
        void 自分自身の枠は衝突しない() {
            ShiftSlotEntity self = slot(1L, DAY1, 9, 12, false, U);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(self));

            assertThat(ledger.conflicts(self, List.of(U), List.of())).isEmpty();
        }

        @Test
        @DisplayName("AC-11 除外した枠（移動元）とは突き合わせない。除外しない別の枠とは突き合わせる")
        void 除外した枠は衝突しない() {
            ShiftSlotEntity source = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity third = slot(3L, DAY1, 10, 13, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(source, target, third));

            assertThat(ledger.conflicts(target, List.of(U), List.of(1L)))
                    .extracting(Conflict::slotId).containsExactly(3L);
            assertThat(ledger.conflicts(target, List.of(U), List.of(1L, 3L))).isEmpty();
        }

        @Test
        @DisplayName("AC-33 論理削除済みの枠は台帳に載らず、conflicts に入らない")
        void AC_33_論理削除済みの枠は衝突しない() {
            ShiftSlotEntity deleted = slot(1L, DAY1, 9, 12, false, U);
            ReflectionTestUtils.setField(deleted, "deletedAt", Instant.parse("2026-03-01T00:00:00Z"));
            ShiftSlotEntity live = slot(3L, DAY1, 10, 11, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(deleted, live, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of()))
                    .as("live(10-11) は 11-14 に接するだけ。削除済み(09-12)は見ない")
                    .isEmpty();
            ShiftSlotEntity target2 = slot(4L, DAY1, 10, 13, false);
            assertThat(ShiftAssignmentOverlapLedger.of(List.of(deleted, live, target2))
                    .conflicts(target2, List.of(U), List.of()))
                    .extracting(Conflict::slotId).containsExactly(3L);
        }

        @Test
        @DisplayName("割当 JSON が null・空配列の枠があっても台帳を作れる")
        void 割当なしの枠を含んでも台帳を作れる() {
            ShiftSlotEntity empty = slot(1L, DAY1, 9, 12, false);
            ReflectionTestUtils.setField(empty, "assignedUserIds", "[]");
            ShiftSlotEntity nullJson = slot(3L, DAY1, 9, 12, false);
            ShiftSlotEntity target = slot(2L, DAY1, 9, 12, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(empty, nullJson, target));

            assertThat(ledger.conflicts(target, List.of(U), List.of())).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 複数人・conflicts の形（AC-9・AC-19）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("複数人・conflicts の形")
    class Shape {

        @Test
        @DisplayName("AC-9 2 人を追加して 1 人だけ重なるとき、conflicts にはその 1 人分だけが入る")
        void AC_9_重なる1人分だけが入る() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            List<Conflict> conflicts = ledger.conflicts(target, List.of(U, V), List.of());

            assertThat(conflicts).hasSize(1);
            assertThat(conflicts.get(0).userId()).isEqualTo(U);
        }

        @Test
        @DisplayName("AC-9 requireNoConflict は重なる 1 人分だけを載せた ShiftAssignmentOverlapException（SHIFT_042）を投げる")
        void AC_9_requireNoConflictは例外を投げる() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            assertThatThrownBy(() -> ledger.requireNoConflict(target, List.of(U, V), List.of()))
                    .isInstanceOfSatisfying(ShiftAssignmentOverlapException.class, ex -> {
                        assertThat(ex.getErrorCode()).isEqualTo(ShiftErrorCode.DUPLICATE_ASSIGNMENT);
                        assertThat(ex.getConflicts()).extracting(Conflict::userId).containsExactly(U);
                    });
        }

        @Test
        @DisplayName("重なりが無いとき requireNoConflict は何も投げない")
        void 重なりが無ければ例外を投げない() {
            ShiftSlotEntity existing = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity target = slot(2L, DAY1, 12, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(existing, target));

            ledger.requireNoConflict(target, List.of(U), List.of());
        }

        @Test
        @DisplayName("AC-19 conflicts は slotId の昇順で、(userId, slotId) の重複がない")
        void AC_19_slotId昇順で重複なし() {
            ShiftSlotEntity high = slot(30L, DAY1, 9, 12, false, U, V);
            ShiftSlotEntity low = slot(10L, DAY1, 10, 13, false, U);
            ShiftSlotEntity target = slot(20L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(high, low, target));

            List<Conflict> conflicts = ledger.conflicts(target, List.of(U, V, U), List.of());

            assertThat(conflicts).extracting(Conflict::slotId).isSorted();
            assertThat(conflicts).extracting(c -> c.userId() + ":" + c.slotId())
                    .containsExactlyInAnyOrder(U + ":10", U + ":30", V + ":30")
                    .doesNotHaveDuplicates();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 台帳の進め方（確定・Greedy で提案どうしを逐次検出するため）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("台帳の進め方")
    class Advance {

        @Test
        @DisplayName("assign した提案は、その後の判定で既存の割当と同じく衝突相手になる")
        void assignした提案は衝突相手になる() {
            ShiftSlotEntity first = slot(1L, DAY1, 9, 12, false);
            ShiftSlotEntity second = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(first, second));
            assertThat(ledger.conflicts(second, List.of(U), List.of())).isEmpty();

            ledger.assign(first, U);

            assertThat(ledger.conflicts(second, List.of(U), List.of()))
                    .extracting(Conflict::slotId).containsExactly(1L);
        }

        @Test
        @DisplayName("unassign すると、その枠はもう衝突相手にならない")
        void unassignすると衝突相手でなくなる() {
            ShiftSlotEntity first = slot(1L, DAY1, 9, 12, false, U);
            ShiftSlotEntity second = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(first, second));
            assertThat(ledger.conflicts(second, List.of(U), List.of())).hasSize(1);

            ledger.unassign(first, U);

            assertThat(ledger.conflicts(second, List.of(U), List.of())).isEmpty();
        }

        @Test
        @DisplayName("unassign は他のメンバーの割当や、同じ枠の別の人を消さない")
        void unassignは他の割当を消さない() {
            ShiftSlotEntity first = slot(1L, DAY1, 9, 12, false, U, V);
            ShiftSlotEntity second = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(first, second));

            ledger.unassign(first, U);

            assertThat(ledger.conflicts(second, List.of(U, V), List.of()))
                    .extracting(Conflict::userId).containsExactly(V);
        }

        @Test
        @DisplayName("AC-23 連鎖（A-B と B-C が重なり A-C は重ならない）を割当時刻順に貪欲に進めると B だけが外れ A と C が残る")
        void AC_23_連鎖では中間のBだけが外れる() {
            ShiftSlotEntity a = slot(1L, DAY1, 9, 12, false);
            ShiftSlotEntity b = slot(2L, DAY1, 11, 14, false);
            ShiftSlotEntity c = slot(3L, DAY1, 13, 16, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(a, b, c));

            List<Long> kept = new ArrayList<>();
            List<Long> dropped = new ArrayList<>();
            // 割当時刻の昇順（A→B→C。B が最古でない前提）で走査し、重ならなければ残す。
            for (ShiftSlotEntity s : List.of(a, b, c)) {
                if (ledger.conflicts(s, List.of(U), List.of()).isEmpty()) {
                    ledger.assign(s, U);
                    kept.add(s.getId());
                } else {
                    dropped.add(s.getId());
                }
            }

            assertThat(kept).containsExactly(1L, 3L);
            assertThat(dropped).containsExactly(2L);
        }

        @Test
        @DisplayName("提案どうしの重なり: 同じ人を重なる 2 枠へ assign すると 2 件目で requireNoConflict が SHIFT_042 を投げる（AC-14/15）")
        void 提案どうしの重なりを検出する() {
            ShiftSlotEntity first = slot(1L, DAY1, 9, 12, false);
            ShiftSlotEntity second = slot(2L, DAY1, 11, 14, false);
            var ledger = ShiftAssignmentOverlapLedger.of(List.of(first, second));
            ledger.requireNoConflict(first, List.of(U), List.of());
            ledger.assign(first, U);

            assertThatThrownBy(() -> ledger.requireNoConflict(second, List.of(U), List.of()))
                    .isInstanceOfSatisfying(ShiftAssignmentOverlapException.class, ex ->
                            assertThat(ex.getConflicts()).extracting(Conflict::slotId).containsExactly(1L));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    private static ShiftSlotEntity slot(Long id, LocalDate date, int startHour, int endHour,
                                        boolean endsNextDay, Long... assigned) {
        ShiftSlotEntity slot = ShiftSlotEntity.builder()
                .scheduleId(1L)
                .slotDate(date)
                .startTime(LocalTime.of(startHour, 0))
                .endTime(LocalTime.of(endHour, 0))
                .endsNextDay(endsNextDay)
                .requiredCount(5)
                .assignedUserIds(assigned.length == 0 ? null : ShiftAssignedUserIds.serialize(List.of(assigned)))
                .build();
        ReflectionTestUtils.setField(slot, "id", id);
        return slot;
    }
}
