package com.mannschaft.app.forms;

import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import com.mannschaft.app.forms.entity.FormTemplateEntity;
import com.mannschaft.app.forms.repository.FormSubmissionRepository;
import com.mannschaft.app.forms.repository.FormTemplateRepository;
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
 * CMP-261124-0159 PR-D3: フォーム（テンプレート一覧・提出一覧・提出詳細・CSV・PDF）の閲覧上限 Matrix IT（AC-0159-22）。
 *
 * <p>非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 在籍サポーター（是正前データ）・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-22-1: フォーム（テンプレート一覧・提出一覧・提出詳細・CSV・PDF）の閲覧上限 Matrix（AC-0159-22）")
class FormsScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager d3TransactionManager;
    @Autowired private FormTemplateRepository templateRepository;
    @Autowired private FormSubmissionRepository submissionRepository;
    private Long templateId;
    private Long submissionId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "forms.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        templateId = templateRepository.save(FormTemplateEntity.builder().scopeType("teams").scopeId(fx.teamId)
                .name("PRD3 フォーム").description("PR-D3（権限なしに見せてはならない）").status(FormStatus.PUBLISHED)
                .createdBy(fx.user(ScopeContentFixture.Actor.ADMIN)).version(0L).build()).getId();
        submissionId = submissionRepository.save(FormSubmissionEntity.builder().templateId(templateId)
                .scopeType("teams").scopeId(fx.teamId).status(SubmissionStatus.SUBMITTED)
                .submittedBy(fx.user(ScopeContentFixture.Actor.SUPPORTER)).version(0L).build()).getId();
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@template" -> String.valueOf(templateId);
            case "@submission" -> String.valueOf(submissionId);
            default -> super.resolveParam(name, value);
        };
    }

    @AfterEach
    void deleteD3Rows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM form_submission_values WHERE submission_id = :id").setParameter("id", submissionId).executeUpdate();
            em.createNativeQuery("DELETE FROM form_submissions WHERE scope_type = 'teams' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM form_templates WHERE scope_type = 'teams' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("V-0159-22-1: フォーム（テンプレート一覧・提出一覧・提出詳細・CSV・PDF）の全読み取り経路（経路台帳 R-forms-1〜R-forms-8）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-forms-1", "R-forms-2", "R-forms-3", "R-forms-4", "R-forms-5", "R-forms-6", "R-forms-7", "R-forms-8"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-22）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では提出者の在籍サポーターの PDF 閲覧（認可は通る）は本戦役前と同一（AC-0159-22）")
    void 公開チームの在籍サポーターの成功経路は従来どおり() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        for (String id : java.util.List.of("R-forms-2")) {
            ScopeContentMatrixTable.Route route = ScopeContentMatrixTable.load(matrixFile()).routes().stream()
                    .filter(r -> r.id().equals(id)).findFirst().orElseThrow();
            assertThat(perform(route, ScopeContentFixture.Actor.SUPPORTER).status())
                    .as("%s 公開チームのサポーター（PDF は未生成なので、閲覧は通って 409）", id).isEqualTo(409);
        }
    }

    @Test
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターは自分の提出の詳細を従来どおり見られる（AC-0159-22・CMP-261226-0551 B3）")
    void 公開チームの在籍サポーターは自分の提出の詳細を見られる() throws Exception {
        // 他人の詳細は MEMBER でも404になったため、MEMBER が ALLOW の経路を回す publicTeamSupporterKeepsAccess では検査されない
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable.Route route = ScopeContentMatrixTable.load(matrixFile()).routes().stream()
                .filter(r -> r.id().equals("R-forms-5")).findFirst().orElseThrow();
        assertThat(perform(route, ScopeContentFixture.Actor.SUPPORTER).status()).isEqualTo(200);
    }
}
