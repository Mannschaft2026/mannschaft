package com.mannschaft.app.shiftbudget.closecorrection;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261224-1312: 締め後訂正の差額仕訳（{@code SHIFT_BUDGET_CORRECTION}）の金額は、取引の一覧・詳細・CSV の
 * いずれでも組織 BUDGET_ADMIN の閲覧者にだけ返す。ほかの取引の金額は従来どおり。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-1312 締め後訂正の差額仕訳の金額の公開範囲（実DB・実Security）")
class MonthlyCloseCorrectionTransactionAmountIT extends MonthlyCloseCorrectionTestBase {

    private Long budgetAdmin;
    private Long allocationId;
    private Long lineId;
    private Long viewer;
    private Long monthlyId;
    private Long correctionId;
    private Long manualId;
    private Long paymentId;

    @BeforeEach
    void correctClosedMonth() throws Exception {
        FeatureFlagTestSupport.enable(featureFlags, caches, "FEATURE_EXTENDED_SCOPE_ENABLED");
        allocationId = allocation("50000");
        lineId = planned(allocationId, workerId, "1200", "4");
        closeJune();
        postCorrection(adminId, allocationId, modify(lineId, "3", "1200", 0, "時間の訂正")).andExpect(status().isCreated());

        // 詳細はチームの仕訳なので、閲覧者はチームにも在籍させる（予算の権限は組織で判定する）
        budgetAdmin = adminId;
        joinTeam(budgetAdmin);
        viewer = newUser();
        grantBudget(viewer, orgId, false);
        joinTeam(viewer);

        monthlyId = originalJournalId(allocationId);
        correctionId = ((Number) journals(allocationId, SOURCE_CORRECTION).get(0).get("id")).longValue();
        manualId = insertTransaction(fiscalYearId, categoryId, "TEAM", teamId, "700", null, "手入力の支出");
        paymentId = insertTransaction(fiscalYearId, categoryId, "ORGANIZATION", orgId, "900", "MEMBER_PAYMENT",
                "会費の自動記帳");
    }

    private void joinTeam(Long userId) {
        tx.executeWithoutResult(s -> MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId,
                RoleKind.MEMBER));
    }

    private Long insertTransaction(Long fy, Long category, String scopeType, Long scopeId, String amount,
                                   String sourceType, String title) {
        jdbc.update("INSERT INTO budget_transactions (fiscal_year_id, category_id, scope_type, scope_id, "
                        + "transaction_type, amount, transaction_date, title, is_auto_recorded, source_type, source_id, "
                        + "approval_status, recorded_by, version, created_at, updated_at) VALUES (?, ?, ?, ?, "
                        + "'EXPENSE', ?, '2026-06-30', ?, 0, ?, NULL, 'APPROVED', ?, 0, NOW(), NOW())",
                fy, category, scopeType, scopeId, new BigDecimal(amount), title, sourceType, adminId);
        return jdbc.queryForObject("SELECT MAX(id) FROM budget_transactions WHERE fiscal_year_id = ?", Long.class, fy);
    }

    // ───────────── HTTP ─────────────

    private JsonNode listRows(Long actorId) throws Exception {
        return data(mvc.perform(as(get("/api/v1/organizations/" + orgId + "/budget/transactions")
                .param("fiscalYearId", fiscalYearId.toString()).param("size", "100"), actorId, orgId))
                .andExpect(status().isOk()));
    }

    private static JsonNode row(JsonNode rows, Long id) {
        for (JsonNode r : rows) {
            if (r.path("id").asLong() == id) {
                return r;
            }
        }
        throw new AssertionError("取引が一覧に無い: " + id);
    }

    private JsonNode detailOf(Long actorId, Long transactionId, String scopeType, Long scopeId) throws Exception {
        return data(mvc.perform(as(get("/api/v1/budget/transactions/" + transactionId)
                .param("scopeType", scopeType).param("scopeId", scopeId.toString()), actorId, orgId))
                .andExpect(status().isOk()));
    }

    private List<String> csvLines(Long actorId, Long fy) throws Exception {
        byte[] body = mvc.perform(as(get("/api/v1/budget/fiscal-years/" + fy + "/export"), actorId, orgId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return new String(body, StandardCharsets.UTF_8).lines().toList();
    }

    /** 説明列が一致する行の金額列（列: 日付,カテゴリ,種別,金額,説明,支払方法,参照番号,承認状態）。 */
    private static String csvAmount(List<String> lines, String titlePart) {
        List<String[]> found = lines.stream().map(l -> l.split(",", -1))
                .filter(c -> c[4].contains(titlePart)).toList();
        assertThat(found).hasSize(1);
        assertThat(found.get(0)).hasSize(8);
        return found.get(0)[3];
    }

    private static void assertAmount(JsonNode row, String expected) {
        assertThat(row.path("amount").isNumber()).as("amount=%s", row.path("amount")).isTrue();
        assertThat(row.path("amount").decimalValue()).isEqualByComparingTo(expected);
    }

    private static void assertHidden(JsonNode row) {
        assertThat(row.has("amount")).as("項目は残る").isTrue();
        assertThat(row.path("amount").isNull()).as("amount=%s", row.path("amount")).isTrue();
    }

    // ───────────── 一覧（AC1・AC4・AC5） ─────────────

    @Test
    @DisplayName("AC1 一覧: BUDGET_ADMIN でない副管理者には差額仕訳の金額だけが null（行と他の項目は従来どおり）")
    void 一覧_予算管理者でなければ差額仕訳の金額はnull() throws Exception {
        JsonNode rows = listRows(viewer);

        assertThat(rows).hasSize(4);
        JsonNode correction = row(rows, correctionId);
        assertHidden(correction);
        assertThat(correction.path("description").asText()).contains("締め後訂正");
        assertThat(correction.path("transactionDate").asText()).isEqualTo("2026-06-30");
        assertThat(correction.path("categoryId").asLong()).isEqualTo(categoryId);
        assertAmount(row(rows, monthlyId), "4800");
        assertAmount(row(rows, manualId), "700");
        assertAmount(row(rows, paymentId), "900");
    }

    @Test
    @DisplayName("AC4・AC5 一覧: 組織 BUDGET_ADMIN にはすべての金額を返す")
    void 一覧_予算管理者には金額を返す() throws Exception {
        JsonNode rows = listRows(budgetAdmin);

        assertAmount(row(rows, correctionId), "-1200");
        assertAmount(row(rows, monthlyId), "4800");
        assertAmount(row(rows, manualId), "700");
        assertAmount(row(rows, paymentId), "900");
    }

    // ───────────── 詳細（AC2・AC4・AC5） ─────────────

    @Test
    @DisplayName("AC2 詳細: 在籍するだけのメンバーにも BUDGET_ADMIN でない副管理者にも差額仕訳の金額は null")
    void 詳細_予算管理者でなければ差額仕訳の金額はnull() throws Exception {
        for (Long actor : List.of(workerId, viewer)) {
            JsonNode correction = detailOf(actor, correctionId, "TEAM", teamId);
            assertHidden(correction);
            assertThat(correction.path("description").asText()).contains("締め後訂正");
            assertAmount(detailOf(actor, monthlyId, "TEAM", teamId), "4800");
            assertAmount(detailOf(actor, manualId, "TEAM", teamId), "700");
            assertAmount(detailOf(actor, paymentId, "ORGANIZATION", orgId), "900");
        }
    }

    @Test
    @DisplayName("AC4 詳細: 組織 BUDGET_ADMIN には差額仕訳の金額を返す")
    void 詳細_予算管理者には金額を返す() throws Exception {
        assertAmount(detailOf(budgetAdmin, correctionId, "TEAM", teamId), "-1200");
    }

    // ───────────── CSV（AC3・AC4・AC5） ─────────────

    @Test
    @DisplayName("AC3 CSV: BUDGET_ADMIN でない副管理者には差額仕訳の金額の列だけが空（見出し・列数は不変）")
    void csv_予算管理者でなければ差額仕訳の金額は空() throws Exception {
        List<String> lines = csvLines(viewer, fiscalYearId);

        assertThat(lines).hasSize(5);
        assertThat(lines.get(0)).isEqualTo("\uFEFF日付,カテゴリ,種別,金額,説明,支払方法,参照番号,承認状態");
        assertThat(csvAmount(lines, "締め後訂正")).isEmpty();
        assertThat(csvAmount(lines, "自動集計")).isEqualTo("4800");
        assertThat(csvAmount(lines, "手入力の支出")).isEqualTo("700");
        assertThat(csvAmount(lines, "会費の自動記帳")).isEqualTo("900");
    }

    @Test
    @DisplayName("AC4 CSV: 組織 BUDGET_ADMIN には差額仕訳の金額を出す")
    void csv_予算管理者には金額を出す() throws Exception {
        assertThat(csvAmount(csvLines(budgetAdmin, fiscalYearId), "締め後訂正")).isEqualTo("-1200");
    }

    // ───────────── AC6（閉じる側） ─────────────

    @Test
    @DisplayName("AC6 SYSTEM_ADMIN は BUDGET_ADMIN の代わりにならない（在籍だけの SYSTEM_ADMIN には差額仕訳の金額は null）")
    void SYSTEM_ADMINだけでは金額を出さない() throws Exception {
        Long sys = newUser();
        grantSystemAdmin(sys);
        // 在籍の無い SYSTEM_ADMIN は取引そのものを読めない（CSV は403のまま）
        mvc.perform(as(get("/api/v1/budget/fiscal-years/" + fiscalYearId + "/export"), sys, orgId))
                .andExpect(status().isForbidden());

        joinTeam(sys);

        assertHidden(detailOf(sys, correctionId, "TEAM", teamId));
        assertAmount(detailOf(sys, manualId, "TEAM", teamId), "700");
    }

    @Test
    @DisplayName("AC6 組織の権限で判定できない年度（チームの年度）の差額仕訳は、組織の予算担当を兼ねるチーム管理者にも金額を出さない")
    void チームの年度の差額仕訳は金額を出さない() throws Exception {
        Long teamAdmin = teamBudgetAdmin();
        grantBudget(teamAdmin, orgId, true);
        jdbc.update("INSERT INTO budget_fiscal_years (scope_type, scope_id, name, start_date, end_date, status, "
                + "created_by, version, created_at, updated_at) VALUES ('TEAM', ?, 'チーム年度', '2026-04-01', "
                + "'2027-03-31', 'OPEN', ?, 0, NOW(), NOW())", teamId, teamAdmin);
        Long teamFy = jdbc.queryForObject("SELECT MAX(id) FROM budget_fiscal_years WHERE scope_type = 'TEAM' "
                + "AND scope_id = ?", Long.class, teamId);
        Long teamCategory = tx.execute(s -> insertCategory(teamFy));
        Long id = insertTransaction(teamFy, teamCategory, "TEAM", teamId, "-500", SOURCE_CORRECTION, "差額の行");

        assertHidden(detailOf(teamAdmin, id, "TEAM", teamId));
        assertThat(csvAmount(csvLines(teamAdmin, teamFy), "差額の行")).isEmpty();
    }

    // ───────────── 並びの指定（AC8） ─────────────

    /** 差額仕訳の金額だけが違う年度を作る。id の順は 高い・訂正・低い で、金額の順とは一致させない。 */
    private Long sortFixture(String correctionAmount) {
        Long fy = tx.execute(s -> insertFiscalYear(orgId, adminId));
        Long category = tx.execute(s -> insertCategory(fy));
        insertDated(fy, category, "-1199", null, "高い", "2026-06-10");
        insertDated(fy, category, correctionAmount, SOURCE_CORRECTION, "訂正", "2026-06-20");
        insertDated(fy, category, "-1201", null, "低い", "2026-06-20");
        return fy;
    }

    /** 訂正仕訳は DB トリガーで更新できないため、日付を指定して作る。 */
    private void insertDated(Long fy, Long category, String amount, String sourceType, String title, String date) {
        jdbc.update("INSERT INTO budget_transactions (fiscal_year_id, category_id, scope_type, scope_id, "
                        + "transaction_type, amount, transaction_date, title, is_auto_recorded, source_type, source_id, "
                        + "approval_status, recorded_by, version, created_at, updated_at) VALUES (?, ?, 'TEAM', ?, "
                        + "'EXPENSE', ?, ?, ?, 0, ?, NULL, 'APPROVED', ?, 0, NOW(), NOW())",
                fy, category, teamId, new BigDecimal(amount), date, title, sourceType, adminId);
    }

    /** 応答の状態と、並んだ行の摘要。解決できない並びの指定はエラーの種類を返す。 */
    private String order(Long actorId, Long fy, String... query) {
        var request = get("/api/v1/organizations/" + orgId + "/budget/transactions").param("fiscalYearId",
                fy.toString());
        for (String pair : query) {
            String[] kv = pair.split("=", 2);
            request = request.param(kv[0], kv[1]);
        }
        try {
            var response = mvc.perform(as(request, actorId, orgId)).andReturn().getResponse();
            if (response.getStatus() != 200) {
                return "status " + response.getStatus();
            }
            List<String> titles = new ArrayList<>();
            objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data")
                    .forEach(r -> titles.add(r.path("description").asText()));
            return String.join(",", titles);
        } catch (Exception e) {
            return "error " + e.getClass().getSimpleName();
        }
    }

    @Test
    @DisplayName("AC8 BUDGET_ADMIN でない閲覧者の金額順の指定は効かない（差額仕訳の位置が金額で決まらない）")
    void 並び_予算管理者でなければ金額順は効かない() {
        Long small = sortFixture("-1200");
        Long large = sortFixture("99999");

        for (Long fy : List.of(small, large)) {
            assertThat(order(viewer, fy, "sort=amount,asc")).isEqualTo("高い,訂正,低い");
            assertThat(order(viewer, fy, "sort=amount,desc")).isEqualTo("高い,訂正,低い");
            // 残りの並びは保ち、同じ順位は id 順
            assertThat(order(viewer, fy, "sort=transactionDate,desc", "sort=amount,asc")).isEqualTo("訂正,低い,高い");
            assertThat(order(viewer, fy, "sort=amount,asc", "sort=transactionDate,desc")).isEqualTo("訂正,低い,高い");
            // 1件ずつ送っても重複・欠落が無い
            List<String> pages = new ArrayList<>();
            for (int page = 0; page < 3; page++) {
                pages.add(order(viewer, fy, "sort=amount,desc", "size=1", "page=" + page));
            }
            assertThat(pages).containsExactly("高い", "訂正", "低い");
        }
    }

    @Test
    @DisplayName("AC8 属性の指定ゆれでも差額仕訳の金額で並びが変わらない")
    void 並び_指定ゆれでも金額順にならない() {
        Long small = sortFixture("-1200");
        Long large = sortFixture("99999");

        // Spring Data が amount と解決する指定ゆれは、予算管理者には金額順として効く
        for (String sort : List.of("Amount,asc", "amount_,asc", "amount,asc,ignorecase")) {
            assertThat(order(budgetAdmin, large, "sort=" + sort)).as("sort=%s", sort).isEqualTo("低い,高い,訂正");
            for (Long fy : List.of(small, large)) {
                assertThat(order(viewer, fy, "sort=" + sort)).as("sort=%s", sort).isEqualTo("高い,訂正,低い");
            }
        }
        // ほかの並びは保つ
        assertThat(order(viewer, large, "sort=title,Amount,desc"))
                .isEqualTo(order(viewer, small, "sort=title,Amount,desc"));
        // 解決できない指定は誰の要求でも一覧を返さない
        for (String sort : List.of("AMOUNT,asc", "_amount,asc", "amount.value,asc", " amount,asc")) {
            for (Long actor : List.of(viewer, budgetAdmin)) {
                assertThat(order(actor, large, "sort=" + sort)).as("sort=%s", sort).startsWith("status ");
            }
        }
    }

    @Test
    @DisplayName("AC8 回帰: 予算管理者と、差額仕訳の無い年度の閲覧者は従来どおり金額順")
    void 並び_予算管理者と訂正の無い年度は金額順() {
        Long fy = sortFixture("99999");
        Long plain = tx.execute(s -> insertFiscalYear(orgId, adminId));
        Long category = tx.execute(s -> insertCategory(plain));
        insertTransaction(plain, category, "TEAM", teamId, "300", null, "中");
        insertTransaction(plain, category, "TEAM", teamId, "500", null, "大");
        insertTransaction(plain, category, "TEAM", teamId, "100", null, "小");

        assertThat(order(budgetAdmin, fy, "sort=amount,asc")).isEqualTo("低い,高い,訂正");
        assertThat(order(budgetAdmin, fy, "sort=amount,desc")).isEqualTo("訂正,高い,低い");
        assertThat(order(viewer, plain, "sort=amount,asc")).isEqualTo("小,中,大");
        assertThat(order(viewer, plain, "sort=amount,desc")).isEqualTo("大,中,小");
    }

    // ───────────── 監査ログ ─────────────

    @Test
    @DisplayName("監査ログ: 訂正の全種別の記録は対象と訂正番号だけを持ち、増減額を持たない")
    void 監査ログの訂正の記録は増減額を持たない() throws Exception {
        String cancelId = data(postCorrection(adminId, allocationId, cancel(lineId, 1, "計上の取消"))
                .andExpect(status().isCreated())).path("id").asText();
        String reversalId = data(postReversal(adminId, allocationId, cancelId, 2, "取消を戻す")
                .andExpect(status().isCreated())).path("id").asText();
        postReversal(adminId, allocationId, reversalId, 3, "取消の取消").andExpect(status().isCreated());
        postCorrection(adminId, allocationId, add(workerId, LocalDate.of(2026, 6, 15), null, null, "1", "1200", 4,
                "勤務の追加")).andExpect(status().isCreated());

        // 監査ログは非同期で書かれる
        await().atMost(Duration.ofSeconds(30)).until(() -> auditMetadata().size() == 5);

        List<String> kinds = new ArrayList<>();
        for (String metadata : auditMetadata()) {
            JsonNode node = objectMapper.readTree(metadata);
            assertThat(node.fieldNames()).toIterable().containsExactlyInAnyOrder(
                    "allocation_id", "target_month", "correction_id", "kind", "revision");
            assertThat(node.path("allocation_id").asLong()).isEqualTo(allocationId);
            assertThat(node.path("target_month").asText()).isEqualTo(JUNE_KEY);
            kinds.add(node.path("kind").asText());
        }
        assertThat(kinds).containsExactlyInAnyOrder("MODIFY", "CANCEL", "REVERSAL", "REVERSAL", "ADD");
    }

    private List<String> auditMetadata() {
        return jdbc.queryForList("SELECT metadata FROM audit_logs WHERE event_type = "
                + "'SHIFT_BUDGET_CORRECTION_RECORDED' AND organization_id = ?", String.class, orgId);
    }
}
