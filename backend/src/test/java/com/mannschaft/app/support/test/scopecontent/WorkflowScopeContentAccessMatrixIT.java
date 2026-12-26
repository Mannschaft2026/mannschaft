package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestStepEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestStepRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W8: V-0159-W8-2: ワークフロー（テンプレート一覧・詳細、申請一覧・詳細）の閲覧上限 Matrix（AC-25 への寄与）。
 *
 * <p>表: {@code scope_content_matrix/workflow.yaml}。非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は
 * 本戦役前どおり 2xx、在籍サポーター・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。</p>
 *
 * <p>申請は<b>在籍のない GUEST</b>が申請者の申請を seed する。申請者本人の「高速パス」にも上限が AND されること
 * （非公開チームでは申請者でも在籍が無ければ部外者と同一応答）を表の GUEST の行で固定する。申請の詳細は申請者本人・承認者・
 * 管理者にしか見えないため、MEMBER と SUPPORTER を承認者にし、承認者の経路にも上限が AND されることを SUPPORTER の行で固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-W8-2: ワークフローの閲覧上限 Matrix（AC-25 への寄与）")
class WorkflowScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String FORMS_FLAG = "FEATURE_WORKFLOW_FORMS_ENABLED";

    @Autowired private WorkflowTemplateRepository templateRepository;
    @Autowired private WorkflowRequestRepository requestRepository;
    @Autowired private WorkflowRequestStepRepository stepRepository;
    @Autowired private WorkflowRequestApproverRepository approverRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager tm;

    private Long templateId;
    private Long requestId;
    private Long otherTeamRequestId;
    /** seed 前のフォーム機能フラグの状態（null=行が無かった）。後始末で元に戻す。 */
    private Boolean formsFlagBefore;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "workflow.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@template".equals(value)) {
            return String.valueOf(templateId);
        }
        if ("@request".equals(value)) {
            return String.valueOf(requestId);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Optional<FeatureFlagEntity> existing = featureFlagRepository.findByFlagKey(FORMS_FLAG);
        formsFlagBefore = existing.map(FeatureFlagEntity::getIsEnabled).orElse(null);
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FORMS_FLAG);

        Long admin = fx.user(Actor.ADMIN);
        templateId = seedTemplate(fx.teamId, admin, "上限試練の申請テンプレート");
        Long otherTemplate = seedTemplate(fx.otherTeamId, fx.user(Actor.OTHER_TEAM_MEMBER), "上限試練の他チームテンプレート");
        // 申請者は在籍のない GUEST（申請者本人の高速パスにも上限が掛かることを表で固定する）
        requestId = requestRepository.save(WorkflowRequestEntity.builder()
                .templateId(templateId).scopeType("teams").scopeId(fx.teamId).title("上限試練の申請")
                .requestedBy(fx.user(Actor.GUEST)).build()).getId();
        Long stepId = stepRepository.save(WorkflowRequestStepEntity.builder()
                .requestId(requestId).stepOrder(1).build()).getId();
        for (Actor approver : new Actor[]{Actor.MEMBER, Actor.SUPPORTER}) {
            approverRepository.save(WorkflowRequestApproverEntity.builder()
                    .requestStepId(stepId).approverUserId(fx.user(approver)).build());
        }
        otherTeamRequestId = requestRepository.save(WorkflowRequestEntity.builder()
                .templateId(otherTemplate).scopeType("teams").scopeId(fx.otherTeamId).title("上限試練の他チーム申請")
                .requestedBy(fx.user(Actor.OTHER_TEAM_MEMBER)).build()).getId();
    }

    private Long seedTemplate(Long teamId, Long createdBy, String name) {
        return templateRepository.save(WorkflowTemplateEntity.builder()
                .scopeType("teams").scopeId(teamId).name(name).createdBy(createdBy).build()).getId();
    }

    /** 作成したテストデータと、変えた共有のフォーム機能フラグを元に戻す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRowsAndRestoreFlag() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            for (Long teamId : new Long[]{fixture.teamId, fixture.otherTeamId}) {
                em.createNativeQuery("DELETE FROM workflow_requests WHERE scope_type = 'teams' AND scope_id = :id")
                        .setParameter("id", teamId).executeUpdate();
                em.createNativeQuery("DELETE FROM workflow_templates WHERE scope_type = 'teams' AND scope_id = :id")
                        .setParameter("id", teamId).executeUpdate();
            }
            featureFlagRepository.findByFlagKey(FORMS_FLAG).ifPresent(flag -> {
                if (formsFlagBefore == null) {
                    featureFlagRepository.delete(flag);
                } else {
                    flag.updateFlag(formsFlagBefore, null);
                    featureFlagRepository.save(flag);
                }
            });
        });
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    @Test
    @DisplayName("V-0159-W8-2: ワークフローの全読み取り経路（経路台帳 R-workflow-1〜4）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-workflow-1", "R-workflow-2", "R-workflow-3",
                        "R-workflow-4"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-25 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("公開チームでは、在籍のない申請者本人は自分の申請を従来どおり読める（高速パスの回帰）")
    void 公開チームの申請者本人は従来どおり() throws Exception {
        Route detail = new Route("requester", "GET", "/api/v1/teams/{teamId}/workflow-requests/" + requestId,
                Map.of(), Map.of());
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        try {
            Response own = perform(detail, Actor.GUEST);
            assertThat(own.status()).as("公開チームの申請者本人は従来どおり 200: %s", own).isBetween(200, 299);
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
        }
        Response capped = perform(detail, Actor.GUEST);
        assertThat(sameAsOutsider(capped, perform(detail, Actor.OUTSIDER)))
                .as("非公開チームでは申請者本人でも在籍が無ければ部外者と同一応答: %s", capped).isTrue();
    }

    @Test
    @DisplayName("在籍を失い user_roles に ADMIN だけ残った人は、非公開チームの申請・テンプレートを読めず部外者と同一応答（公開チームでは従来どおり）")
    void 在籍なしロール残存は上限を越える() throws Exception {
        // フィクスチャの利用者 ID は基準値＋区分の序数（0〜9）。10 以降は空いている。
        Long staleAdmin = fixture.user(Actor.ADMIN) + 15L;
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, staleAdmin);
            MembershipTestHelper.insertUserRole(em, staleAdmin, "ADMIN", fixture.teamId, null);
            em.flush();
        });
        try {
            String base = "/api/v1/teams/" + fixture.teamId;
            for (String path : new String[]{base + "/workflow-requests/" + requestId, base + "/workflow-requests",
                    base + "/workflow-templates/" + templateId, base + "/workflow-templates"}) {
                Response outsider = ScopeContentAdHocRequests.get(mvc, objectMapper, path,
                        fixture.user(Actor.OUTSIDER));
                Response stale = ScopeContentAdHocRequests.get(mvc, objectMapper, path, staleAdmin);
                assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
                assertThat(sameAsOutsider(stale, outsider)).as("%s 在籍なし・ロール残存は部外者と同一: %s / %s", path,
                        stale, outsider).isTrue();
            }
            // 公開チームでは申請詳細の ADMIN 判定（user_roles）は従来どおり通る（上限は非公開チームだけを絞る）
            setTeamVisibility("SUPPORTERS_AND_ABOVE");
            try {
                Response publicTeam = ScopeContentAdHocRequests.get(mvc, objectMapper,
                        base + "/workflow-requests/" + requestId, staleAdmin);
                assertThat(publicTeam.status()).as("公開チームでは従来どおり 200: %s", publicTeam).isBetween(200, 299);
            } finally {
                setTeamVisibility("MEMBERS_AND_ABOVE");
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", staleAdmin)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", staleAdmin).executeUpdate();
            });
        }
    }

    @Test
    @DisplayName("別チームの申請・テンプレート ID を自チームの URL で引いても、不在 ID と同一の応答（IDOR 防止）")
    void 他チームのIDは不在と同一応答() throws Exception {
        Long otherTemplateId = new TransactionTemplate(tm).execute(t -> ((Number) em.createNativeQuery(
                "SELECT id FROM workflow_templates WHERE scope_type = 'teams' AND scope_id = :id")
                .setParameter("id", fixture.otherTeamId).getSingleResult()).longValue());
        for (Actor actor : new Actor[]{Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER}) {
            Response foreignRequest = perform(new Route("idor-1", "GET",
                    "/api/v1/teams/{teamId}/workflow-requests/" + otherTeamRequestId, Map.of(), Map.of()), actor);
            Response absentRequest = perform(new Route("idor-1a", "GET",
                    "/api/v1/teams/{teamId}/workflow-requests/987654321", Map.of(), Map.of()), actor);
            assertThat(foreignRequest.status()).as("%s 他チームの申請は 404", actor).isEqualTo(404);
            assertThat(sameAsOutsider(foreignRequest, absentRequest)).as("%s 申請: %s / %s", actor, foreignRequest,
                    absentRequest).isTrue();
            Response foreignTemplate = perform(new Route("idor-2", "GET",
                    "/api/v1/teams/{teamId}/workflow-templates/" + otherTemplateId, Map.of(), Map.of()), actor);
            Response absentTemplate = perform(new Route("idor-2a", "GET",
                    "/api/v1/teams/{teamId}/workflow-templates/987654321", Map.of(), Map.of()), actor);
            assertThat(foreignTemplate.status()).as("%s 他チームのテンプレートは 404", actor).isEqualTo(404);
            assertThat(sameAsOutsider(foreignTemplate, absentTemplate)).as("%s テンプレート: %s / %s", actor,
                    foreignTemplate, absentTemplate).isTrue();
        }
    }
}
