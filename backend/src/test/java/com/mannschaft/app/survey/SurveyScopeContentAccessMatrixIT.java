package com.mannschaft.app.survey;

import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D3: アンケート（一覧・詳細・集計）の閲覧上限 Matrix IT（AC-0159-16）。
 *
 * <p>非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 在籍サポーター（是正前データ）・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-16-1: アンケート（一覧・詳細・集計）の閲覧上限 Matrix（AC-0159-16）")
class SurveyScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager d3TransactionManager;
    @Autowired private SurveyRepository surveyRepository;
    private Long surveyId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "survey.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        surveyId = surveyRepository.save(SurveyEntity.builder().scopeType("TEAM").scopeId(fx.teamId)
                .title("PRD3 アンケート").description("PR-D3（権限なしに見せてはならない）").status(SurveyStatus.PUBLISHED)
                .createdBy(fx.user(ScopeContentFixture.Actor.SUPPORTER)).build()).getId();
        // 作成者は在籍サポーター（是正前データ）: 作成者の成功経路にも親チーム上限が効くことを固定する（AC-0159-16）
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@survey" -> String.valueOf(surveyId);
            default -> super.resolveParam(name, value);
        };
    }

    @AfterEach
    void deleteD3Rows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM surveys WHERE scope_type = 'TEAM' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("V-0159-16-1: アンケート（一覧・詳細・集計）の全読み取り経路（経路台帳 R-survey-1〜R-survey-5）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-survey-1", "R-survey-2", "R-survey-3", "R-survey-4", "R-survey-5"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-16）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では作成者の在籍サポーターの結果・回答者一覧の取得は本戦役前と同一（AC-0159-16）")
    void 公開チームの在籍サポーターの成功経路は従来どおり() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        for (String id : java.util.List.of("R-survey-1", "R-survey-2")) {
            ScopeContentMatrixTable.Route route = ScopeContentMatrixTable.load(matrixFile()).routes().stream()
                    .filter(r -> r.id().equals(id)).findFirst().orElseThrow();
            assertThat(perform(route, ScopeContentFixture.Actor.SUPPORTER).status())
                    .as("%s 公開チームのサポーター", id).isBetween(200, 299);
        }
    }
}
