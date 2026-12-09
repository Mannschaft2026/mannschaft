package com.mannschaft.app.survey;

import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D3: アンケート結果（スコープ無しパスの {@code GET /api/v1/surveys/{id}/results} と
 * {@code /results/team-breakdown}）の閲覧上限（AC-0159-16）。経路台帳（チーム系パスだけが対象）の外にある経路を実データで固定する。
 *
 * <p>作成者は在籍サポーター（是正前データ）。在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答になること。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-16-2: アンケート結果・チーム別内訳の閲覧上限（AC-0159-16）")
class SurveyResultsScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String RESULTS = "/api/v1/surveys/{surveyId}/results";
    private static final String BREAKDOWN = "/api/v1/surveys/{surveyId}/results/team-breakdown";

    @Autowired private PlatformTransactionManager d3TransactionManager;
    @Autowired private SurveyRepository surveyRepository;
    private Long surveyId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "_survey_results.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        surveyId = surveyRepository.save(SurveyEntity.builder().scopeType("TEAM").scopeId(fx.teamId)
                .title("PRD3 結果").description("PR-D3").status(SurveyStatus.PUBLISHED)
                .resultsVisibility(ResultsVisibility.ALWAYS)
                .createdBy(fx.user(Actor.SUPPORTER)).build()).getId();
    }

    @Override
    protected String resolveParam(String name, String value) {
        return "@survey".equals(value) ? String.valueOf(surveyId) : super.resolveParam(name, value);
    }

    @AfterEach
    void deleteD3Rows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> em
                .createNativeQuery("DELETE FROM surveys WHERE scope_type = 'TEAM' AND scope_id = :id")
                .setParameter("id", fixture.teamId).executeUpdate());
    }

    private Route route(String id, String path) {
        return new Route(id, "GET", path, Map.of("surveyId", "@survey"), Map.of());
    }

    @Test
    @DisplayName("V-0159-16-2: 結果取得は、管理者には返り、在籍サポーター（作成者）・GUEST・他チーム・他組織は部外者と同一応答")
    void 結果取得は権限なしが部外者と同一応答() throws Exception {
        Route results = route("R-survey-results", RESULTS);
        assertThat(perform(results, Actor.ADMIN).status()).as("ADMIN").isBetween(200, 299);
        Response outsider = perform(results, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response actual = perform(results, actor);
            assertThat(sameAsOutsider(actual, outsider)).as("%s: actual=%s outsider=%s", actor, actual, outsider).isTrue();
        }
    }

    /** 在籍（memberships）を失い、チームの ADMIN ロール（user_roles）だけが残った利用者を作る。 */
    private Long createRoleOnlyAdmin() {
        Long id = fixture.user(Actor.OUTSIDER) + 200;
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            com.mannschaft.app.support.test.MembershipTestHelper.insertActiveUser(em, id);
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, id, "ADMIN", fixture.teamId, null);
        });
        return id;
    }

    private void deleteRoleOnlyAdmin(Long id) {
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", id).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
        });
    }

    private Response performAs(String path, Long userId) throws Exception {
        org.springframework.test.web.servlet.MvcResult result = mvc.perform(
                org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get(path.replace("{surveyId}", String.valueOf(surveyId)))
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            com.fasterxml.jackson.databind.JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }

    @Test
    @DisplayName("V-0159-16-2: チーム別内訳は、在籍中の ADMIN には返り、在籍だけ失い ADMIN ロールが残った人・在籍サポーター（作成者）・GUEST 等は部外者と同一応答")
    void チーム別内訳は上限が効く() throws Exception {
        Route breakdown = route("R-survey-breakdown", BREAKDOWN);
        assertThat(perform(breakdown, Actor.ADMIN).status()).as("在籍中の ADMIN").isBetween(200, 299);
        Response outsider = perform(breakdown, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response actual = perform(breakdown, actor);
            assertThat(sameAsOutsider(actual, outsider)).as("%s: actual=%s outsider=%s", actor, actual, outsider).isTrue();
        }
        Long roleOnly = createRoleOnlyAdmin();
        try {
            for (String path : List.of(BREAKDOWN, RESULTS)) {
                Response actual = performAs(path, roleOnly);
                Response expected = performAs(path, fixture.user(Actor.OUTSIDER));
                assertThat(sameAsOutsider(actual, expected))
                        .as("%s 在籍なし・ADMIN ロール残存: actual=%s outsider=%s", path, actual, expected).isTrue();
            }
        } finally {
            deleteRoleOnlyAdmin(roleOnly);
        }
    }

    @Test
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では作成者の在籍サポーターに結果が返る（回帰）")
    void 公開チームの作成者サポーターは結果が返る() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(perform(route("R-survey-results", RESULTS), Actor.SUPPORTER).status()).isBetween(200, 299);
    }
}
