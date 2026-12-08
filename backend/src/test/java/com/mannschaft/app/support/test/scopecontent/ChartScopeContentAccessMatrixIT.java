package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartRecordRepository;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W6: カルテ（一覧・詳細・PDF・薬剤レシピ・問診票・経過・設定・テンプレート）の親チーム上限 Matrix IT
 * （F00 §20.5.2 chart 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織・在籍を失って ADMIN ロールだけ残った人は、部外者と同一の 403（COMMON_002）。
 * 詳細系は認可を存在確認より先に行うため、権限なしの区分には対象の有無が漏れない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W6 chart の親チーム上限 Matrix IT")
class ChartScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private ChartRecordRepository chartRecordRepository;
    @Autowired private PlatformTransactionManager tm;

    /** 別チームのカルテ（URL のチームで引いても不在と同一応答であることの検証用）。 */
    private Long otherTeamChartId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "chart.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        otherTeamChartId = chartRecordRepository.saveAndFlush(ChartRecordEntity.builder()
                .teamId(fx.otherTeamId)
                .customerUserId(fx.user(Actor.OTHER_TEAM_MEMBER))
                .visitDate(LocalDate.now())
                .build()).getId();
    }

    /** 基底の後始末（フィクスチャ削除）より先に走る。 */
    @AfterEach
    void deleteSeededData() {
        if (fixture == null || otherTeamChartId == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> em.createNativeQuery(
                "DELETE FROM chart_records WHERE id = :id").setParameter("id", otherTeamChartId).executeUpdate());
    }

    private Long otherTeamTargetId(String name) {
        return otherTeamChartId;
    }

    @TestFactory
    @DisplayName("他チームのカルテの ID を URL のチームで引いても、不在の ID と同一応答（IDOR）")
    Stream<DynamicTest> 他チームのIDはURLのチームで引いても不在と同一応答() {
        List<DynamicTest> tests = new ArrayList<>();
        for (String[] target : new String[][]{
                {"詳細", "/api/v1/teams/{teamId}/charts/{targetId}"},
                {"薬剤レシピ", "/api/v1/teams/{teamId}/charts/{targetId}/formulas"},
                {"問診票", "/api/v1/teams/{teamId}/charts/{targetId}/intake-form"},
                {"PDF", "/api/v1/teams/{teamId}/charts/{targetId}/pdf"}}) {
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
                tests.add(DynamicTest.dynamicTest(target[0] + " " + actor, () -> {
                    Response other = perform(new Route("IDOR", "GET", target[1],
                            Map.of("targetId", String.valueOf(otherTeamTargetId(target[0]))), Map.of()), actor);
                    Response absent = perform(new Route("IDOR", "GET", target[1],
                            Map.of("targetId", "987654321"), Map.of()), actor);
                    assertThat(other.status()).as("%s %s 他チームの ID は不在扱い: %s", target[0], actor, other)
                            .isEqualTo(404);
                    assertThat(sameAsOutsider(other, absent))
                            .as("%s %s 他チームの ID は不在の ID と同一応答: other=%s absent=%s", target[0], actor, other, absent)
                            .isTrue();
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @TestFactory
    @DisplayName("在籍なし・ADMIN ロールだけ残った人は部外者と同一応答")
    Stream<DynamicTest> 在籍なしのロールだけの管理者は部外者と同一応答() {
        return roleOnlyAdminIsConcealed();
    }
}
