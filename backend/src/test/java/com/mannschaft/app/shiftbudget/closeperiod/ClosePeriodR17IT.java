package com.mannschaft.app.shiftbudget.closeperiod;

import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 PR-α Codex 検分 r17 の指摘（P2 日次候補の索引・P3 二重確定）の再発防止（実DB）。
 *
 * <p>実装前の red 理由: 手動締めが指定期間 M の期間行を、締め処理の前の確定と締めのループとで2回確定していた
 * （独立 TX と締め日設定行の FOR UPDATE が2回走る）。日次候補の後続期間チェックが期間テーブルとの結合後の日付比較で、
 * 締めイベントの (allocation_id, active_month) 一意索引で後続1件に絞れなかった。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 α Codex 検分 r17（実DB）")
class ClosePeriodR17IT extends ClosePeriodTestBase {

    @Autowired
    private ShiftBudgetMonthlyCloseEventRepository closeEventRepository;

    @Test
    @DisplayName("r17 P3 指定期間だけを締める手動締めは、指定期間の期間行の確定（ensureFixed）を1回しか行わない")
    void 指定期間だけの手動締めは期間の確定を1回だけ行う() throws Exception {
        allocation(d("2026-04-01"), d("2026-04-30"));
        worked(d("2026-04-10"), workerId);

        close("2026-04").andExpect(status().isOk());

        verify(hooks, times(1)).beforeEnsureFixed(eq(orgId), eq(YearMonth.of(2026, 4)));
        verify(hooks, times(1)).beforeEnsureFixed(anyLong(), any());
        assertThat(fixedPeriods(orgId)).hasSize(1);
    }

    @Test
    @DisplayName("r17 P3 追いつきを伴う手動締めでも、指定期間と追いつく前の期間の確定はそれぞれ1回")
    void 追いつきを伴う手動締めでも期間ごとの確定は1回() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-05-31"));
        worked(d("2026-04-10"), workerId);
        worked(d("2026-05-10"), workerId);

        close("2026-05").andExpect(status().isOk());

        verify(hooks, times(1)).beforeEnsureFixed(eq(orgId), eq(YearMonth.of(2026, 5)));
        verify(hooks, times(1)).beforeEnsureFixed(eq(orgId), eq(YearMonth.of(2026, 4)));
        verify(hooks, times(2)).beforeEnsureFixed(anyLong(), any());
        assertThat(closedEvents(allocationId)).extracting(e -> e.get("target_month"))
                .containsExactlyInAnyOrder("2026-04", "2026-05");
    }

    @Test
    @DisplayName("r17 P2 日次候補の後続期間チェックは、締めイベントの (allocation_id, active_month) 一意索引で後続1件を引く（EXPLAIN）")
    void 日次候補の後続期間チェックは一意索引を使う() throws Exception {
        // 先頭の期間だけが締め済みの長期割当（後続期間チェックが評価される形）
        Long allocationId = allocation(d("2026-04-01"), d("2026-06-30"));
        worked(d("2026-04-10"), workerId);
        coordinator.closeAll(d("2026-05-01"));
        assertThat(closedEvents(allocationId)).hasSize(1);
        jdbc.execute("ANALYZE TABLE shift_budget_monthly_close_events, shift_budget_close_periods, shift_budget_allocations");

        String sql = ShiftBudgetMonthlyCloseEventRepository.class
                .getMethod("findDailyCandidateAllocationIds", LocalDate.class).getAnnotation(Query.class).value()
                .replace(":yesterday", "'2026-05-01'");
        List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql);

        assertThat(plan).filteredOn(row -> "e5".equals(row.get("table")))
                .as("後続期間のイベントは一意索引で引く: %s", plan)
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.get("key")).isEqualTo("uq_sbmce_allocation_active_month");
                    // allocation_id と active_month の2列とも使い1件に絞る（eq_ref）。割当の先頭一致（ref・key_len=8）だけで履歴を走査しない
                    assertThat(row.get("type")).isEqualTo("eq_ref");
                    assertThat(Integer.parseInt(String.valueOf(row.get("key_len")))).isGreaterThan(8);
                });
        assertThat(closeEventRepository.findDailyCandidateAllocationIds(d("2026-05-01")))
                .as("未締めの後続期間が残るので候補に入る").contains(allocationId);
    }}
