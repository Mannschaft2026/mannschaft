package com.mannschaft.app.shiftbudget.closeperiod;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.time.LocalTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 α Codex 指摘 P2: 公開中スケジュールに担当者 JSON を保持した削除済み勤務枠が残る
 * 旧データを検証する。ネイティブ SQL には {@code @SQLRestriction} が効かないため、削除済みの勤務枠を明示的に除外しないと
 * 未計上候補・整合取消・締めの対象選定に「削除済みの勤務」が有効なものとして混ざる（実DB）。
 */
@DisplayName("CMP-260909-2152 α 削除済み勤務枠を未計上候補・整合取消・締め対象から除外する")
class ClosePeriodDeletedSlotIT extends ClosePeriodTestBase {

    @Autowired private ShiftSlotRepository slotRepository;
    @Autowired private ShiftBudgetConsumptionService consumptionService;
    @Autowired private ShiftBudgetConsumptionReconcileBatchService reconcileBatch;

    /** 既存スケジュールに勤務枠（9:00〜17:00）を1つ足す。戻り値は勤務枠 ID。 */
    private long addSlot(long scheduleId, LocalDate date, Long... userIds) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < userIds.length; i++) {
            json.append(i == 0 ? "" : ",").append(userIds[i]);
        }
        json.append(']');
        return tx.execute(s -> {
            ShiftSlotEntity slot = ShiftSlotEntity.builder().scheduleId(scheduleId).slotDate(date)
                    .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(17, 0)).requiredCount(userIds.length)
                    .assignedUserIds(json.toString()).build();
            em.persist(slot);
            em.flush();
            return slot.getId();
        });
    }

    /** 公開中の親表に削除済みの枠が残る旧データを用意する。 */
    private void prepareLegacyDeletedSlot(long slotId) {
        tx.executeWithoutResult(status -> assertThat(slotRepository.softDeleteById(slotId)).isOne());
        assertThat(jdbc.queryForObject("SELECT assigned_user_ids IS NOT NULL AND deleted_at IS NOT NULL FROM shift_slots WHERE id = ?",
                Boolean.class, slotId)).as("前提: 担当者 JSON を残したまま論理削除されている").isTrue();
    }

    @Test
    @DisplayName("チーム割当: 締め済み期間の未計上候補に、削除済み勤務枠の担当は出ない")
    void チーム割当の未計上候補に削除済み勤務枠が出ない() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        worked(d("2026-04-10"), workerId);
        // 公開済みだが記録していない勤務（未計上候補になる）
        long[] uncountedShift = shift(d("2026-04-12"), worker2);
        close("2026-04").andExpect(status().isOk());

        JsonNode before = data(uncounted(adminId, allocationId, "2026-04").andExpect(status().isOk())).path("items");
        assertThat(before).as("前提: 削除前は未計上候補に出る").hasSize(1);

        prepareLegacyDeletedSlot(uncountedShift[1]);

        JsonNode after = data(uncounted(adminId, allocationId, "2026-04").andExpect(status().isOk())).path("items");
        assertThat(after).as("削除済み勤務枠は未計上候補に出ない").isEmpty();
    }

    @Test
    @DisplayName("組織全体割当: 締め済み期間の未計上候補に、削除済み勤務枠の担当は出ない")
    void 組織全体割当の未計上候補に削除済み勤務枠が出ない() throws Exception {
        Long allocationId = allocation(orgId, null, fiscalYearId, categoryId, d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        worked(d("2026-04-10"), workerId);
        long[] uncountedShift = shift(d("2026-04-12"), worker2);
        close("2026-04").andExpect(status().isOk());

        JsonNode before = data(uncounted(adminId, allocationId, "2026-04").andExpect(status().isOk())).path("items");
        assertThat(before).as("前提: 削除前は未計上候補に出る").hasSize(1);

        prepareLegacyDeletedSlot(uncountedShift[1]);

        JsonNode after = data(uncounted(adminId, allocationId, "2026-04").andExpect(status().isOk())).path("items");
        assertThat(after).as("削除済み勤務枠は未計上候補に出ない").isEmpty();
    }

    @Test
    @DisplayName("整合取消（遅延再実行と同じ cancelAllForShift）: 公開中のまま削除された勤務枠の担当は有効と判定せず PLANNED を取消・減算する")
    void 整合取消は削除済み勤務枠の担当を有効と判定しない() {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        long deletedSlot = addSlot(s[0], d("2026-04-11"), worker2);
        publish(s[0]);
        assertThat(liveStatus(deletedSlot, worker2)).isEqualTo("PLANNED");
        assertThat(consumedAmount(allocationId)).isEqualByComparingTo("16000");

        prepareLegacyDeletedSlot(deletedSlot);
        consumptionService.cancelAllForShift(s[0]);

        assertThat(liveStatus(deletedSlot, worker2)).as("削除済み勤務枠の PLANNED は取り消される").isNull();
        assertThat(liveStatus(s[1], workerId)).as("生きている勤務枠は残る").isEqualTo("PLANNED");
        assertThat(consumedAmount(allocationId)).isEqualByComparingTo("8000");
    }

    @Test
    @DisplayName("整合バッチ: 公開中スケジュールの削除済み勤務枠に残った PLANNED を孤児として拾い、取消・減算する")
    void 整合バッチは削除済み勤務枠のPLANNEDを取り消す() {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        long deletedSlot = addSlot(s[0], d("2026-04-11"), worker2);
        publish(s[0]);
        prepareLegacyDeletedSlot(deletedSlot);

        // 他テストの残骸で 1 回の上限（BATCH_SIZE）を超えても対象へ届くよう、収束するまで回す
        for (int i = 0; i < 20 && reconcileBatch.reconcileOrphanConsumptions() > 0; i++) {
            // 収束待ち
        }

        assertThat(liveStatus(deletedSlot, worker2)).as("削除済み勤務枠の PLANNED は整合バッチが取り消す").isNull();
        assertThat(liveStatus(s[1], workerId)).as("生きている勤務枠は残る").isEqualTo("PLANNED");
        assertThat(consumedAmount(allocationId)).isEqualByComparingTo("8000");
    }

    @Test
    @DisplayName("整合バッチの監査ログ: 有効枠と削除済み枠が混在する公開中シフトでは、実際に取り消した行の組織・件数だけを記録する")
    void 整合バッチの監査ログは実際の取消結果の組織と件数だけを記録する() {
        // 同じチームが2組織に加盟し、勤務日で計上先の組織が分かれる（4/10 は組織A、4/11〜 は組織B）
        long[] other = otherOrganization();
        Long orgB = other[0];
        tx.executeWithoutResult(st -> insertTeamOrgMembership(teamId, orgB));
        Long allocationA = allocation(d("2026-04-01"), d("2026-04-10"));
        Long allocationB = allocation(orgB, teamId, other[3], other[4], d("2026-04-11"), d("2026-04-30"));
        Long workerB1 = worker(teamId, orgB);
        Long workerB2 = worker(teamId, orgB);
        long[] s = shift(d("2026-04-10"), workerId);
        long deletedSlot = addSlot(s[0], d("2026-04-11"), workerB1);
        long aliveSlotB = addSlot(s[0], d("2026-04-12"), workerB2);
        publish(s[0]);
        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(liveStatus(deletedSlot, workerB1)).isEqualTo("PLANNED");
        assertThat(liveStatus(aliveSlotB, workerB2)).isEqualTo("PLANNED");

        prepareLegacyDeletedSlot(deletedSlot);
        for (int i = 0; i < 20 && reconcileBatch.reconcileOrphanConsumptions() > 0; i++) {
            // 収束待ち
        }

        assertThat(liveStatus(deletedSlot, workerB1)).as("削除済み枠だけが取り消される").isNull();
        assertThat(liveStatus(aliveSlotB, workerB2)).isEqualTo("PLANNED");
        assertThat(liveStatus(s[1], workerId)).isEqualTo("PLANNED");
        assertThat(consumedAmount(allocationA)).isEqualByComparingTo("8000");
        assertThat(consumedAmount(allocationB)).isEqualByComparingTo("8000");

        // 監査ログは @Async で書かれる。全件が書き終わるのを待ってから（2秒後以降）、組織・件数を照合する
        org.awaitility.Awaitility.await().pollDelay(java.time.Duration.ofSeconds(2))
                .atMost(java.time.Duration.ofSeconds(30)).untilAsserted(() -> {
                    java.util.List<java.util.Map<String, Object>> audits = jdbc.queryForList(
                            "SELECT organization_id, CAST(JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.cancelled_count')) AS SIGNED) AS cnt "
                                    + "FROM audit_logs WHERE event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED' "
                                    + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.shift_schedule_id')) = ? "
                                    + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.source')) = 'RECONCILE_BATCH' ORDER BY id",
                            String.valueOf(s[0]));
                    assertThat(audits).as("取り消した組織Bの1件だけ（取り消していない組織Aには出さない）")
                            .extracting(r -> ((Number) r.get("organization_id")).longValue()).containsExactly(orgB);
                    assertThat(((Number) audits.get(0).get("cnt")).longValue())
                            .as("cancelled_count は実際に取り消した件数").isEqualTo(1L);
                });
    }

    @Test
    @DisplayName("CMP-260909-2152 r20 P2 記録（遅延記録の回収・公開リスナーと同じ経路）: 呼出側が枠を読んだ後に枠が削除されたら、親ロックの下で枠が見つからず副作用なしでスキップする")
    void 親ロック下で枠が見つからなければ記録しない() {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        publish(s[0]);
        // 枠一覧の読み取りから記録までの間に、旧仕様で論理削除された枠を再現する。
        long lateSlot = addSlot(s[0], d("2026-04-11"), worker2);
        prepareLegacyDeletedSlot(lateSlot);
        long generation = jdbc.queryForObject("SELECT publication_generation FROM shift_schedules WHERE id = ?",
                Long.class, s[0]);
        java.math.BigDecimal before = consumedAmount(allocationId);

        ShiftBudgetConsumptionService.RecordResult result = consumptionService.recordSingleConsumption(allocationId, s[0],
                lateSlot, worker2, new java.math.BigDecimal("1000"), new java.math.BigDecimal("8.00"), d("2026-04-11"),
                generation);

        assertThat(result).isEqualTo(ShiftBudgetConsumptionService.RecordResult.SKIPPED_SLOT_DELETED);
        assertThat(liveStatus(lateSlot, worker2)).as("削除済みの勤務を再計上しない").isNull();
        assertThat(consumedAmount(allocationId)).as("消化額を増やさない").isEqualByComparingTo(before);
    }

    @Test
    @DisplayName("締め（Prepare の対象選定）: 削除済み勤務枠の PLANNED は確定せず、生きている勤務だけが CONFIRMED になる")
    void 締めは削除済み勤務枠のPLANNEDを確定しない() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        Long worker2 = worker(teamId, orgId);
        long[] s = shift(d("2026-04-10"), workerId);
        long deletedSlot = addSlot(s[0], d("2026-04-11"), worker2);
        publish(s[0]);
        prepareLegacyDeletedSlot(deletedSlot);

        close("2026-04").andExpect(status().isOk());

        assertThat(liveStatus(s[1], workerId)).isEqualTo("CONFIRMED");
        assertThat(liveStatus(deletedSlot, worker2)).as("削除済み勤務枠の消化は締めで確定しない").isNotEqualTo("CONFIRMED");
        assertThat(confirmedAmount(allocationId)).isEqualByComparingTo("8000");
    }
}
