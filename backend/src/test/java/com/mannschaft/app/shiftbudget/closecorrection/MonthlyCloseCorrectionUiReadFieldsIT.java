package com.mannschaft.app.shiftbudget.closecorrection;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.UuidBytes;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 訂正画面の読み取り項目（BE-1〜BE-3）。
 *
 * <p>確定済み消化の明細に {@code work_date}・{@code close_period_key}、割当の締め期間一覧に {@code closed} を返す。
 * 組織の締め期間一覧には {@code closed} を出さない。表・認可・解除・訂正の規則は変えない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 訂正画面の読み取り項目（実DB・実HTTP）")
class MonthlyCloseCorrectionUiReadFieldsIT extends MonthlyCloseCorrectionTestBase {

    private static final YearMonth APRIL = YearMonth.of(2026, 4);
    private static final YearMonth MAY = YearMonth.of(2026, 5);
    private static final LocalDate APRIL_1 = LocalDate.of(2026, 4, 1);
    private static final LocalDate APRIL_END = LocalDate.of(2026, 4, 30);
    private static final LocalDate MAY_1 = LocalDate.of(2026, 5, 1);
    private static final LocalDate MAY_END = LocalDate.of(2026, 5, 31);

    // ───────────── BE-1 締め期間キー ─────────────

    @Test
    @DisplayName("BE-1 4月・5月を別々に締めた割当の各明細は、work_date とそれぞれの締め期間キーを返す")
    void 別々の締めの明細はそれぞれの期間キー() throws Exception {
        today(LocalDate.of(2026, 7, 1));
        Long allocationId = aprilToMay();
        Long april = planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        Long may = planned(allocationId, workerId, "1500", "2", LocalDate.of(2026, 5, 20));
        closePeriod(APRIL);
        closePeriod(MAY);

        JsonNode data = confirmed(allocationId);

        assertLine(data, april, "2026-04-10", "2026-04");
        assertLine(data, may, "2026-05-20", "2026-05");
    }

    @Test
    @DisplayName("BE-1 15日締めでは勤務日の暦月ではなく締め期間キーを返す")
    void 十五日締めは締め期間キー() throws Exception {
        today(LocalDate.of(2026, 3, 1));
        setClosingDay(15, "2026-04");
        today(LocalDate.of(2026, 7, 1));
        Long allocationId = aprilToMay();
        Long first = planned(allocationId, workerId, "1200", "4", LocalDate.of(2026, 4, 10));
        Long second = planned(allocationId, workerId, "1300", "4", LocalDate.of(2026, 4, 20));
        closePeriod(APRIL);
        closePeriod(MAY);

        JsonNode data = confirmed(allocationId);

        assertLine(data, first, "2026-04-10", "2026-04");
        assertLine(data, second, "2026-04-20", "2026-05");
    }

    // ───────────── BE-2 印の無い旧明細 ─────────────

    @Test
    @DisplayName("BE-2 印の無い旧明細: 旧締めが1件ならその期間キー")
    void 旧締め1件はその期間() throws Exception {
        Long allocationId = aprilToMay();
        Long line = legacyLine(allocationId, LocalDate.of(2026, 4, 10));
        legacyCloseEvent(allocationId, "2026-04", APRIL_1, APRIL_END, APRIL_END, 9_000_001L);

        assertLine(confirmed(allocationId), line, "2026-04-10", "2026-04");
    }

    @Test
    @DisplayName("BE-2 旧締め1件で仕訳と明細の合計が食い違っても期間キーは返し、訂正は BUDGET_033 で止まる")
    void 合計不一致でも期間キーは返す() throws Exception {
        Long allocationId = allocation("50000");
        Long line = legacyLine(allocationId, LocalDate.of(2026, 6, 10));
        monthlyJournal(allocationId, "100");
        legacyCloseEvent(allocationId, JUNE_KEY, JUNE_1, JUNE_END, JUNE_END, originalJournalId(allocationId));

        assertLine(confirmed(allocationId), line, "2026-06-10", JUNE_KEY);
        postCorrection(adminId, allocationId, modify(line, "3", "1200", 0, "訂正"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUDGET_033"));
    }

    @Test
    @DisplayName("BE-2 旧締めが2件なら、合計が偶然一致していても期間キーは null")
    void 旧締め2件はnull() throws Exception {
        Long allocationId = aprilToMay();
        Long april = legacyLine(allocationId, LocalDate.of(2026, 4, 10));
        Long may = legacyLine(allocationId, LocalDate.of(2026, 5, 10));
        legacyCloseEvent(allocationId, "2026-04", APRIL_1, APRIL_END, APRIL_END, 9_000_002L);
        legacyCloseEvent(allocationId, "2026-05", MAY_1, MAY_END, MAY_END, 9_000_003L);

        JsonNode data = confirmed(allocationId);

        assertLine(data, april, "2026-04-10", null);
        assertLine(data, may, "2026-05-10", null);
    }

    @Test
    @DisplayName("BE-2 締めが無い旧明細の期間キーは null")
    void 締めなしはnull() throws Exception {
        Long allocationId = aprilToMay();
        Long line = legacyLine(allocationId, LocalDate.of(2026, 4, 10));

        assertLine(confirmed(allocationId), line, "2026-04-10", null);
    }

    @Test
    @DisplayName("BE-2 通常締めと旧締めの混在: 印のある明細は自分の締め、印の無い明細は唯一の旧締め")
    void 通常締めと旧締めの混在() throws Exception {
        today(LocalDate.of(2026, 7, 1));
        Long allocationId = aprilToMay();
        Long legacy = legacyLine(allocationId, LocalDate.of(2026, 4, 10));
        legacyCloseEvent(allocationId, "2026-04", APRIL_1, APRIL_END, APRIL_END, 9_000_004L);
        Long normal = planned(allocationId, workerId, "1500", "2", LocalDate.of(2026, 5, 20));
        closePeriod(MAY);

        JsonNode data = confirmed(allocationId);

        assertLine(data, legacy, "2026-04-10", "2026-04");
        assertLine(data, normal, "2026-05-20", "2026-05");
    }

    // ───────────── closed ─────────────

    @Test
    @DisplayName("割当の締め期間一覧は CLOSED の期間だけ closed=true（PREPARED・ABORTED は false）")
    void 割当の期間一覧のclosed() throws Exception {
        Long allocationId = allocation("50000");
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                APRIL_1, JUNE_END, allocationId);
        legacyCloseEvent(allocationId, "2026-04", APRIL_1, APRIL_END, APRIL_END, 9_000_005L);
        unfinishedEvent(allocationId, "2026-05", MAY_1, MAY_END, "PREPARED");
        unfinishedEvent(allocationId, "2026-06", JUNE_1, JUNE_END, "ABORTED");

        JsonNode items = periods(allocationId).path("items");

        assertThat(items).hasSize(3);
        Map<String, Boolean> closed = new LinkedHashMap<>();
        for (JsonNode item : items) {
            assertThat(item.path("closed").isBoolean()).as("closed が無い: %s", item).isTrue();
            closed.put(item.path("period_key").asText(), item.path("closed").asBoolean());
        }
        assertThat(closed).containsExactly(Map.entry("2026-04", true), Map.entry("2026-05", false),
                Map.entry("2026-06", false));
    }

    @Test
    @DisplayName("別の割当の締めは closed に混ざらない")
    void 別の割当の締めは混ざらない() throws Exception {
        Long closedAllocation = allocation("50000");
        legacyCloseEvent(closedAllocation, JUNE_KEY, JUNE_1, JUNE_END, JUNE_END, 9_000_006L);
        Long otherTeam = tx.execute(s -> {
            Long team = insertTeam();
            insertTeamOrgMembership(team, orgId);
            return team;
        });
        Long openAllocation = allocation(orgId, otherTeam, fiscalYearId, categoryId, "50000");

        assertThat(periods(openAllocation).path("items").path(0).path("closed").asBoolean(true)).isFalse();
    }

    @Test
    @DisplayName("組織の締め期間一覧には closed の項目が無い")
    void 組織の期間一覧にclosedは無い() throws Exception {
        Long allocationId = allocation("50000");
        legacyCloseEvent(allocationId, JUNE_KEY, JUNE_1, JUNE_END, JUNE_END, 9_000_007L);

        JsonNode items = data(mvc.perform(as(get("/api/v1/shift-budget/close-periods")
                        .param("from", "2026-04").param("to", "2026-06"), adminId, orgId))
                .andExpect(status().isOk())).path("items");

        assertThat(items).hasSize(3);
        for (JsonNode item : items) {
            assertThat(item.has("period_key")).isTrue();
            assertThat(item.has("closed")).as("%s", item).isFalse();
        }
    }

    // ───────────── BE-3 認可は不変 ─────────────

    @Test
    @DisplayName("BE-3 BUDGET_VIEW のみは confirmed-consumptions が 403（締め期間一覧は読める）")
    void 閲覧者は403() throws Exception {
        Long allocationId = allocation("50000");
        Long viewer = newUser();
        grantBudget(viewer, orgId, false);

        confirmedAs(viewer, orgId, allocationId).andExpect(status().isForbidden());
        mvc.perform(as(get("/api/v1/shift-budget/allocations/" + allocationId + "/close-periods"), viewer, orgId))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("BE-3 他組織の予算担当者: 自組織ヘッダは404、割当の組織ヘッダは403")
    void 他組織は現状どおり() throws Exception {
        Long allocationId = allocation("50000");
        Long foreignOrg = tx.execute(s -> insertOrganization());
        Long foreignAdmin = newUser();
        grantBudget(foreignAdmin, foreignOrg, true);

        confirmedAs(foreignAdmin, foreignOrg, allocationId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_010"));
        confirmedAs(foreignAdmin, orgId, allocationId).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("BE-3（現状固定・別CMP）confirmed-consumptions は SYSTEM_ADMIN 単独を通す")
    void SYSTEM_ADMIN単独は現状固定() throws Exception {
        Long allocationId = allocation("50000");
        Long systemAdmin = newUser();
        grantSystemAdmin(systemAdmin);

        confirmedAs(systemAdmin, orgId, allocationId).andExpect(status().isOk());
    }

    // ───────────── クエリ数 ─────────────

    @Test
    @DisplayName("confirmed-consumptions の SQL 発行数は明細件数に比例しない")
    void 明細件数に比例しない() throws Exception {
        Long allocationId = aprilToMay();
        legacyLine(allocationId, LocalDate.of(2026, 4, 10));
        legacyCloseEvent(allocationId, "2026-04", APRIL_1, APRIL_END, APRIL_END, 9_000_008L);
        confirmed(allocationId);
        long one = statements(() -> confirmed(allocationId));
        for (int i = 0; i < 20; i++) {
            legacyLine(allocationId, LocalDate.of(2026, 4, 11));
        }
        long many = statements(() -> confirmed(allocationId));

        System.out.println("[query-count] confirmed-consumptions 1行=" + one + " 21行=" + many);
        assertThat(many).isEqualTo(one);
    }

    @Test
    @DisplayName("割当の締め期間一覧の SQL 発行数は期間数に比例しない")
    void 期間数に比例しない() throws Exception {
        Long allocationId = allocation("50000");
        legacyCloseEvent(allocationId, JUNE_KEY, JUNE_1, JUNE_END, JUNE_END, 9_000_009L);
        periods(allocationId);
        long one = statements(() -> periods(allocationId));
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                APRIL_1, LocalDate.of(2027, 3, 31), allocationId);
        long twelve = statements(() -> periods(allocationId));

        System.out.println("[query-count] allocation close-periods 1期間=" + one + " 12期間=" + twelve);
        assertThat(twelve).isEqualTo(one);
    }

    // ───────────── 補助 ─────────────

    private Long aprilToMay() {
        Long allocationId = allocation("90000");
        jdbc.update("UPDATE shift_budget_allocations SET period_start = ?, period_end = ? WHERE id = ?",
                APRIL_1, MAY_END, allocationId);
        return allocationId;
    }

    /** 旧締めが確定した、締めイベントの印が無い明細。 */
    private Long legacyLine(Long allocationId, LocalDate workDate) {
        return consumption(allocationId, 1L, nextSlot(), workerId, "1200", "4",
                ShiftBudgetConsumptionStatus.CONFIRMED, workDate);
    }

    private void monthlyJournal(Long allocationId, String amount) {
        jdbc.update("INSERT INTO budget_transactions (fiscal_year_id, category_id, scope_type, scope_id, "
                        + "transaction_type, amount, transaction_date, title, is_auto_recorded, source_type, "
                        + "source_id, approval_status, recorded_by, created_at, updated_at) VALUES (?, ?, 'TEAM', ?, "
                        + "'EXPENSE', ?, ?, '旧締め', 1, ?, ?, 'APPROVED', ?, NOW(), NOW())",
                fiscalYearId, categoryId, teamId, bd(amount), JUNE_END, SOURCE_MONTHLY, allocationId, adminId);
    }

    private void unfinishedEvent(Long allocationId, String periodKey, LocalDate start, LocalDate end, String state) {
        byte[] periodId = UuidBytes.toBytes(UuidV7.generate());
        jdbc.update("INSERT INTO shift_budget_close_periods (id, organization_id, period_key, period_start, "
                + "period_end, closing_day, created_at) VALUES (?, ?, ?, ?, ?, 0, NOW(6))",
                periodId, orgId, periodKey, start, end);
        jdbc.update("INSERT INTO shift_budget_monthly_close_events (id, allocation_id, target_month, close_period_id, "
                        + "journal_date, state, origin, line_count, planned_total, actor_kind, actor_user_id, "
                        + "prepared_at) VALUES (?, ?, ?, ?, ?, ?, 'CLOSE', 0, 0, 'MANUAL', ?, NOW(6))",
                UuidBytes.toBytes(UuidV7.generate()), allocationId, periodKey, periodId, end, state, adminId);
    }

    private org.springframework.test.web.servlet.ResultActions confirmedAs(Long actorId, Long headerOrg,
                                                                           Long allocationId) throws Exception {
        return mvc.perform(as(get("/api/v1/shift-budget/allocations/" + allocationId + "/confirmed-consumptions"),
                actorId, headerOrg));
    }

    private JsonNode confirmed(Long allocationId) throws Exception {
        JsonNode data = data(confirmedAs(adminId, orgId, allocationId).andExpect(status().isOk()));
        System.out.println("[json] confirmed-consumptions " + data);
        return data;
    }

    private JsonNode periods(Long allocationId) throws Exception {
        JsonNode data = data(mvc.perform(as(get("/api/v1/shift-budget/allocations/" + allocationId
                + "/close-periods"), adminId, orgId)).andExpect(status().isOk()));
        System.out.println("[json] close-periods " + data);
        return data;
    }

    private static void assertLine(JsonNode data, Long consumptionId, String workDate, String periodKey) {
        JsonNode line = null;
        for (JsonNode item : data.path("items")) {
            if (item.path("id").asLong() == consumptionId) {
                line = item;
            }
        }
        assertThat(line).as("明細 %s が無い: %s", consumptionId, data).isNotNull();
        assertThat(line.path("work_date").asText()).isEqualTo(workDate);
        assertThat(line.has("close_period_key")).as("キー自体は null でも返す: %s", line).isTrue();
        if (periodKey == null) {
            assertThat(line.path("close_period_key").isNull()).as("%s", line).isTrue();
        } else {
            assertThat(line.path("close_period_key").asText()).isEqualTo(periodKey);
        }
    }

    private interface Call {
        void run() throws Exception;
    }

    private long statements(Call call) throws Exception {
        EntityManagerFactory factory = em.getEntityManagerFactory();
        Statistics statistics = factory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        call.run();
        return statistics.getPrepareStatementCount();
    }
}
