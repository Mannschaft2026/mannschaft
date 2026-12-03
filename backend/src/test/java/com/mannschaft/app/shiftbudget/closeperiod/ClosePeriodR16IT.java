package com.mannschaft.app.shiftbudget.closeperiod;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 PR-α Codex 検分 r16 の指摘（P2×3・P3 の取消記録）の再発防止（実DB）。
 *
 * <p>実装前の red 理由: 仕訳衝突の履歴が既存の PREPARED の再開まで止める、旧締めの取り込み（LEGACY_IMPORT）が割当終了日を覆うと
 * 未締めの期間が残っても日次バッチの候補から外れる、手動締めが指定期間の終了を確定する前に過去期間を締めて書き込む、
 * 勤務枠の移動取消の失敗イベントが Prepare のロールバック後も独立 TX で残る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 α Codex 検分 r16（実DB）")
class ClosePeriodR16IT extends ClosePeriodTestBase {

    /** 手作業の仕訳（同割当・同仕訳日の生存仕訳＝JOURNAL_CONFLICT の原因）を入れ、その ID を返す。 */
    private Long manualJournal(Long allocationId, String date, String amount) {
        jdbc.update("INSERT INTO budget_transactions (fiscal_year_id, category_id, scope_type, scope_id, transaction_type, "
                + "amount, transaction_date, title, is_auto_recorded, source_type, source_id, approval_status, recorded_by, "
                + "version, created_at, updated_at) VALUES (?, ?, 'TEAM', ?, 'EXPENSE', ?, ?, '2152α r16 手作業の仕訳', 1, "
                + "'SHIFT_BUDGET_MONTHLY', ?, 'APPROVED', ?, 0, NOW(), NOW())",
                fiscalYearId, categoryId, teamId, new BigDecimal(amount), date, allocationId, adminId);
        return jdbc.queryForObject("SELECT MAX(id) FROM budget_transactions WHERE source_type = 'SHIFT_BUDGET_MONTHLY' "
                + "AND source_id = ? AND transaction_date = ?", Long.class, allocationId, date);
    }

    @Test
    @DisplayName("r16 P2-1 仕訳衝突の解消後に手動で再締めし、Commit 前に止まって残った PREPARED は、衝突の履歴があっても日次バッチが再開して締める")
    void 仕訳衝突の履歴があっても既存のPREPAREDは日次バッチで再開する() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-04-30"));
        long[] s = worked(d("2026-04-10"), workerId);
        Long conflicting = manualJournal(allocationId, "2026-04-30", "1");
        coordinator.closeAll(d("2026-05-01"));
        assertThat(failedEvents(orgId, "JOURNAL_CONFLICT")).isEqualTo(1);

        // 運用者が衝突仕訳を取り消して手動で再締めしたが、Commit の直前で止まった（PREPARED と POSTED 判定が残る）
        jdbc.update("UPDATE budget_transactions SET deleted_at = NOW() WHERE id = ?", conflicting);
        doThrow(new IllegalStateException("2152α r16: Commit 前の停止を模す")).doCallRealMethod()
                .when(stage).commit(any(), any());
        close("2026-04");
        assertThat(closeEvents(allocationId)).extracting(e -> e.get("state")).containsExactly("ABORTED", "PREPARED");

        coordinator.closeAll(d("2026-05-02"));

        assertThat(closedEvents(allocationId)).as("既存の PREPARED を日次バッチが再開して締める").hasSize(1);
        assertThat(liveStatus(s[1], workerId)).isEqualTo("CONFIRMED");
        assertThat(journals(allocationId)).hasSize(1);
        assertThat(confirmedAmount(allocationId)).isEqualByComparingTo("8000");
    }

    @Test
    @DisplayName("r16 P2-2 旧締めの取り込み（LEGACY_IMPORT）が割当終了日の期間だけを CLOSED にしていても、未締めの前の期間が残る割当は日次バッチの候補に入り回収される")
    void 旧締めの取り込みで生じた期間の抜けを日次バッチで回収する() {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        long[] april = worked(d("2026-04-10"), workerId);
        // 移行前に 5 月だけを旧締めしていた（取り込み migration と同じ形の暦月の期間行・CLOSED／LEGACY_IMPORT）
        Long legacyJournal = manualJournal(allocationId, "2026-05-31", "0");
        jdbc.update("INSERT INTO shift_budget_close_periods (id, organization_id, period_key, period_start, period_end, "
                + "closing_day, created_at) VALUES (UUID_TO_BIN(UUID(), 1), ?, '2026-05', '2026-05-01', '2026-05-31', 0, "
                + "UTC_TIMESTAMP(6))", orgId);
        jdbc.update("INSERT INTO shift_budget_monthly_close_events (id, allocation_id, target_month, close_period_id, "
                + "journal_date, state, origin, line_count, planned_total, actor_kind, actor_user_id, prepared_at, closed_at, "
                + "journal_transaction_id) SELECT UUID_TO_BIN(UUID(), 1), ?, '2026-05', p.id, '2026-05-31', 'CLOSED', "
                + "'LEGACY_IMPORT', 0, 0, 'UNKNOWN', NULL, NOW(6), NOW(6), ? FROM shift_budget_close_periods p "
                + "WHERE p.organization_id = ? AND p.period_key = '2026-05'", allocationId, legacyJournal, orgId);

        coordinator.closeAll(d("2026-06-01"));

        assertThat(closedEvents(allocationId)).extracting(e -> e.get("target_month"))
                .as("取り込み済みの最終期間だけで完了とせず、前の期間も締める").containsExactlyInAnyOrder("2026-04", "2026-05");
        assertThat(liveStatus(april[1], workerId)).isEqualTo("CONFIRMED");
    }

    @Test
    @DisplayName("r16 P2-3 指定期間の終了日当日に未締めの前月もある割当を手動締めし、期間の確定前に締め日が15日→28日へ延長されたら 409 SHIFT_BUDGET_032 で、前月も締めない（副作用なし）")
    void 指定期間の終了を確定してから過去期間を締める() throws Exception {
        today(d("2026-02-01"));
        setClosingDay(15, "2026-03");
        // 2026-04＝3/16〜4/15、2026-05＝4/16〜5/15
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        long[] april = worked(d("2026-04-10"), workerId);
        long[] may = worked(d("2026-05-01"), workerId);
        today(d("2026-05-15"));
        AtomicInteger interrupted = new AtomicInteger();
        doAnswer(inv -> {
            if (interrupted.getAndIncrement() == 0) {
                setClosingDay(28, "2026-05");
            }
            return null;
        }).when(hooks).beforeEnsureFixed(anyLong(), any());

        close("2026-05").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_032"));

        assertThat(interrupted.get()).as("割り込みフックが呼ばれた").isPositive();
        assertThat(closeEvents(allocationId)).as("前月の締めイベントも作らない").isEmpty();
        assertThat(journals(allocationId)).as("前月の仕訳も作らない").isEmpty();
        assertThat(confirmedAmount(allocationId)).isEqualByComparingTo("0");
        assertThat(liveStatus(april[1], workerId)).isEqualTo("PLANNED");
        assertThat(liveStatus(may[1], workerId)).isEqualTo("PLANNED");
        assertThat(fixedPeriods(orgId)).as("期間行も確定しない").isEmpty();
    }

    @Test
    @DisplayName("r16 P3-4 割当範囲外へ移動した勤務の取消の後に Prepare がロールバックしたら、取消も失敗イベントも残らない。再試行で確定した取消は失敗イベントを1件だけ残す")
    void 移動取消の失敗イベントは取消の確定と同時に残る() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        long[] z = worked(d("2026-05-14"), workerId);
        moveSlot(z[1], d("2026-06-14"));
        doThrow(new IllegalStateException("2152α r16: Prepare 失敗を模す")).when(hooks).afterPrepareMarked(anyLong(), any());

        close("2026-05");

        assertThat(liveStatus(z[1], workerId)).as("取消はロールバックされる").isEqualTo("PLANNED");
        assertThat(failedEvents(orgId, "SLOT_MOVED_OUT_OF_ALLOCATION"))
                .as("取り消されていない勤務を取消済みとして通知しない").isZero();

        org.mockito.Mockito.reset(hooks);
        close("2026-05").andExpect(status().isOk());

        assertThat(liveStatus(z[1], workerId)).isNull();
        assertThat(failedEvents(orgId, "SLOT_MOVED_OUT_OF_ALLOCATION")).as("確定した取消1件につき1件").isEqualTo(1);
        assertThat(closedEvents(allocationId)).isNotEmpty();
    }
}
