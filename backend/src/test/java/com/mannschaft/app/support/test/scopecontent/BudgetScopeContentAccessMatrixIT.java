package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.budget.BudgetCategoryType;
import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.BudgetReportType;
import com.mannschaft.app.budget.BudgetTransactionType;
import com.mannschaft.app.budget.entity.BudgetCategoryEntity;
import com.mannschaft.app.budget.entity.BudgetConfigEntity;
import com.mannschaft.app.budget.repository.BudgetConfigRepository;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetReportEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetCategoryRepository;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetReportRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W4: budget（チームの予算の読み取り）と receipt（領収書管理の読み取り）の親チーム上限の回帰 IT
 * （F00 §20.9 AC-0159-25）。
 *
 * <p>表（{@code budget.yaml}）はチームの管理者専用 3 経路。会員が読める予算の入口（取引詳細・報告書の一覧とダウンロード URL）と
 * 領収書プリセット一覧は、ID 直指定または scope をクエリで宣言する経路のため、本クラスの個別検証で 8 区分を固定する。
 * いずれも会計年度・取引・報告書が属する<b>実スコープ</b>で判定されること（別チームの ID を自チームの URL で引けない）を含む。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W4 budget・receipt 親チーム上限 回帰 IT（AC-0159-25）")
class BudgetScopeContentAccessMatrixIT extends AbstractScopeContentStaleAdminMatrixIT {

    @Autowired private BudgetFiscalYearRepository fiscalYearRepository;
    @Autowired private BudgetCategoryRepository categoryRepository;
    @Autowired private BudgetTransactionRepository transactionRepository;
    @Autowired private BudgetReportRepository reportRepository;
    @Autowired private BudgetConfigRepository configRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long fiscalYearId;
    private Long otherFiscalYearId;
    private Long transactionId;
    private Long reportId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "budget.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@fy" -> String.valueOf(fiscalYearId);
            case "@tx" -> String.valueOf(transactionId);
            case "@report" -> String.valueOf(reportId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        LocalDate today = LocalDate.now();
        fiscalYearId = fiscalYearRepository.save(BudgetFiscalYearEntity.builder()
                .scopeType("TEAM").scopeId(fx.teamId).name("上限試練の年度")
                .startDate(today.minusMonths(1)).endDate(today.plusMonths(11)).createdBy(admin).build()).getId();
        otherFiscalYearId = fiscalYearRepository.save(BudgetFiscalYearEntity.builder()
                .scopeType("TEAM").scopeId(fx.otherTeamId).name("上限試練の他チーム年度")
                .startDate(today.minusMonths(1)).endDate(today.plusMonths(11)).createdBy(admin).build()).getId();
        Long categoryId = categoryRepository.save(BudgetCategoryEntity.builder()
                .fiscalYearId(fiscalYearId).name("上限試練の費目").categoryType(BudgetCategoryType.EXPENSE)
                .build()).getId();
        transactionId = transactionRepository.save(BudgetTransactionEntity.builder()
                .fiscalYearId(fiscalYearId).categoryId(categoryId).scopeType("TEAM").scopeId(fx.teamId)
                .transactionType(BudgetTransactionType.EXPENSE).amount(new BigDecimal("1200"))
                .transactionDate(today).title("上限試練の取引").recordedBy(admin).build()).getId();
        reportId = reportRepository.save(BudgetReportEntity.builder()
                .fiscalYearId(fiscalYearId).scopeType("TEAM").scopeId(fx.teamId).reportType(BudgetReportType.MONTHLY)
                .periodStart(today.minusMonths(1)).periodEnd(today).generatedBy(admin).build()).getId();
        configRepository.save(BudgetConfigEntity.builder().scopeType("TEAM").scopeId(fx.teamId)
                .approvalThreshold(new BigDecimal("50000")).build());
        seedStaleAdmin(fx);
    }

    /** 作成したテストデータだけを消す（予算設定は GET 時に既定値が作られるため、その行も消す）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            em.createNativeQuery("DELETE FROM budget_transactions WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createNativeQuery("DELETE FROM budget_reports WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createNativeQuery("DELETE FROM budget_categories WHERE fiscal_year_id IN (:fys)")
                    .setParameter("fys", List.of(fiscalYearId, otherFiscalYearId)).executeUpdate();
            em.createNativeQuery("DELETE FROM budget_fiscal_years WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createNativeQuery("DELETE FROM budget_configs WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
        });
    }

    private Route route(String id, String path) {
        return new Route(id, "GET", path, Map.of(), Map.of());
    }

    /** 会員が読める入口: 権限あり 3 区分は 2xx、権限なし 5 区分は部外者と同一応答（本文に目印を返さない）。 */
    private void assertMemberReadable(Route route, String mark) throws Exception {
        Response outsider = perform(route, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response allowed = perform(route, actor);
            assertThat(allowed.status()).as("%s 権限あり %s は本戦役前どおり 2xx: %s", route.id(), actor, allowed)
                    .isBetween(200, 299);
            if (mark != null) {
                assertThat(allowed.body()).as("%s 権限あり %s には中身が返る", route.id(), actor).contains(mark);
            }
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response denied = perform(route, actor);
            assertThat(sameAsOutsider(denied, outsider))
                    .as("%s 権限なし %s は部外者と同一応答: actual=%s outsider=%s", route.id(), actor, denied, outsider)
                    .isTrue();
            if (mark != null) {
                assertThat(denied.body()).as("%s 権限なし %s には中身を返さない", route.id(), actor).doesNotContain(mark);
            }
        }
        Response stale = performAsUser(route, staleAdminId);
        assertThat(sameAsOutsider(stale, outsider))
                .as("%s 在籍なし・ロール残存の ADMIN は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                .isTrue();
    }

    @Test
    @DisplayName("既存不具合の是正: 予算設定が無いチームの GET は INSERT せず既定値を 2xx で返す（読み取り専用トランザクションでの INSERT による 500・同時 GET の一意制約違反を作らない）")
    void 設定が無いチームの初回取得() throws Exception {
        new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery(
                "DELETE FROM budget_configs WHERE scope_type = 'TEAM' AND scope_id = :id")
                .setParameter("id", fixture.teamId).executeUpdate());
        Response first = perform(route("budget-config-first", "/api/v1/teams/{teamId}/budget/config"), Actor.ADMIN);
        assertThat(first.status()).as("設定が無くても 2xx: %s", first).isBetween(200, 299);
        Number rows = (Number) new TransactionTemplate(tm).execute(t -> em.createNativeQuery(
                "SELECT COUNT(*) FROM budget_configs WHERE scope_type = 'TEAM' AND scope_id = :id")
                .setParameter("id", fixture.teamId).getSingleResult());
        assertThat(rows.longValue()).as("GET は行を作らない").isZero();
    }

    @Test
    @DisplayName("AC-0159-25: 取引詳細（ID 直指定・scope をクエリで宣言）は権限ありに返り、権限なしには部外者と同一応答")
    void 取引詳細() throws Exception {
        assertMemberReadable(route("budget-tx-detail",
                "/api/v1/budget/transactions/" + transactionId + "?scopeId={teamId}&scopeType=TEAM"), "上限試練の取引");
    }

    @Test
    @DisplayName("AC-0159-25: 取引詳細は別チームの取引 ID を自チームの scope で引けない（実スコープで判定）")
    void 取引詳細の別チームID() throws Exception {
        Long otherTx = new TransactionTemplate(tm).execute(t -> {
            Long cat = categoryRepository.save(BudgetCategoryEntity.builder()
                    .fiscalYearId(otherFiscalYearId).name("他チーム費目").categoryType(BudgetCategoryType.EXPENSE)
                    .build()).getId();
            return transactionRepository.save(BudgetTransactionEntity.builder()
                    .fiscalYearId(otherFiscalYearId).categoryId(cat).scopeType("TEAM").scopeId(fixture.otherTeamId)
                    .transactionType(BudgetTransactionType.EXPENSE).amount(new BigDecimal("999"))
                    .transactionDate(LocalDate.now()).title("他チームの取引").recordedBy(fixture.user(Actor.ADMIN))
                    .build()).getId();
        });
        Route other = route("budget-tx-other", "/api/v1/budget/transactions/" + otherTx + "?scopeId={teamId}&scopeType=TEAM");
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response r = perform(other, actor);
            assertThat(isRejection(r)).as("%s 他チームの取引は拒否: %s", actor, r).isTrue();
            assertThat(r.body()).as("他チームの取引名を返さない").doesNotContain("他チームの取引");
        }
    }

    @Test
    @DisplayName("AC-0159-25: 取引一覧に他チームの会計年度 ID を渡しても、実スコープで拒否され中身を返さない（越境）")
    void 取引一覧の別チーム年度() throws Exception {
        Route other = route("budget-3-other", "/api/v1/teams/{teamId}/budget/transactions?fiscalYearId=" + otherFiscalYearId);
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
            Response r = perform(other, actor);
            assertThat(isRejection(r)).as("%s 他チームの年度は拒否: %s", actor, r).isTrue();
        }
    }

    @Test
    @DisplayName("AC-0159-25: 報告書の一覧は権限ありに返り、権限なしには部外者と同一応答")
    void 報告書一覧() throws Exception {
        assertMemberReadable(route("budget-report-list", "/api/v1/budget/fiscal-years/" + fiscalYearId + "/reports"),
                null);
    }

    @Test
    @DisplayName("AC-0159-25: 報告書のダウンロード URL は、権限ありは認可を通過（未生成の報告書の応答）し、権限なしは不在と同一の拒否")
    void 報告書のダウンロードURL() throws Exception {
        Route route = route("budget-report-url", "/api/v1/budget/reports/" + reportId + "/download-url");
        Response outsider = perform(route, Actor.OUTSIDER);
        assertThat(outsider.code()).as("部外者は不在と同じ拒否: %s", outsider)
                .isEqualTo(BudgetErrorCode.BUDGET_010.getCode());
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response passed = perform(route, actor);
            assertThat(passed.code()).as("権限あり %s は認可を通過して未生成の報告書の応答: %s", actor, passed)
                    .isEqualTo(BudgetErrorCode.BUDGET_011.getCode());
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response denied = perform(route, actor);
            assertThat(sameAsOutsider(denied, outsider))
                    .as("権限なし %s は部外者と同一応答: actual=%s outsider=%s", actor, denied, outsider).isTrue();
        }
        Response stale = performAsUser(route, staleAdminId);
        assertThat(sameAsOutsider(stale, outsider)).as("在籍なし・ロール残存の ADMIN は部外者と同一応答: %s", stale).isTrue();
    }

    @Test
    @DisplayName("AC-0159-25: 領収書プリセット一覧（TEAM）は権限ありに返り、権限なしには部外者と同一応答")
    void 領収書プリセット一覧() throws Exception {
        assertMemberReadable(route("receipt-presets",
                "/api/v1/admin/receipt-presets?scopeType=TEAM&scopeId={teamId}"), null);
    }

    @Test
    @DisplayName("AC-0159-25 回帰: 公開チームでは会員が読める予算の入口は在籍サポーターも従来どおり 2xx")
    void 公開チームのサポーターは従来どおり() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        Route route = route("budget-report-list", "/api/v1/budget/fiscal-years/" + fiscalYearId + "/reports");
        Response supporter = perform(route, Actor.SUPPORTER);
        assertThat(supporter.status()).as("公開チームの在籍サポーターは従来どおり 2xx: %s", supporter).isBetween(200, 299);
    }

    @Test
    @DisplayName("AC-0159-25: 在籍なし・ロール残存の ADMIN は、非公開チームでは管理者専用の予算 3 経路でも部外者と同一応答")
    void 在籍なしロール残存の管理者() throws Exception {
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        for (Route route : table.routes()) {
            Response outsider = perform(route, Actor.OUTSIDER);
            Response stale = performAsUser(route, staleAdminId);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
            assertThat(sameAsOutsider(stale, outsider))
                    .as("%s 在籍なし・ロール残存の ADMIN は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                    .isTrue();
        }
    }
}
