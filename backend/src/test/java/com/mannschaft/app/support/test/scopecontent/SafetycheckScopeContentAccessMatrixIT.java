package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.safetycheck.SafetyCheckScopeType;
import com.mannschaft.app.safetycheck.SafetyCheckStatus;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.entity.SafetyCheckTemplateEntity;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import com.mannschaft.app.safetycheck.repository.SafetyCheckTemplateRepository;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W2: safetycheck（安否確認の一覧・履歴・詳細・結果集計・未回答者・テンプレート）の
 * 親チーム上限 Matrix IT（F00 §20.9）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）は部外者と同一応答であること。加えて、在籍を失い
 * user_roles に ADMIN だけが残った利用者（在籍なし・ロール残存）が結果集計を読めないこと。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W2 safetycheck の親チーム上限 Matrix IT")
class SafetycheckScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private SafetyCheckRepository checkRepository;
    @Autowired private SafetyCheckTemplateRepository templateRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long checkId;
    private Long templateId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix_off_ledger", "safetycheck.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@check" -> String.valueOf(checkId);
            case "@template" -> String.valueOf(templateId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        checkId = checkRepository.save(SafetyCheckEntity.builder()
                .scopeType(SafetyCheckScopeType.TEAM).scopeId(fx.teamId).title("上限試練の安否確認")
                .status(SafetyCheckStatus.ACTIVE).totalTargetCount(3).createdBy(fx.user(Actor.ADMIN))
                .build()).getId();
        templateId = templateRepository.save(SafetyCheckTemplateEntity.builder()
                .scopeType(SafetyCheckScopeType.TEAM).scopeId(fx.teamId).templateName("上限試練のテンプレート")
                .title("上限試練").message("本文").createdBy(fx.user(Actor.ADMIN)).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM safety_checks WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM safety_check_templates WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("在籍を失い user_roles に ADMIN だけ残った利用者は、非公開チームの結果集計・未回答者を部外者と同一応答で拒否される")
    void 在籍なしロール残存の管理者は結果を読めない() throws Exception {
        long formerAdmin = 9_599_000_000L + (fixture.teamId % 1_000_000L);
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, formerAdmin);
            MembershipTestHelper.insertUserRole(em, formerAdmin, "ADMIN", fixture.teamId, null);
        });
        try {
            for (String path : new String[]{"/api/v1/safety-checks/{id}/results", "/api/v1/safety-checks/{id}/unresponded"}) {
                String resolved = path.replace("{id}", String.valueOf(checkId));
                var route = new ScopeContentMatrixTable.Route("adhoc", "GET", resolved, java.util.Map.of(),
                        java.util.Map.of());
                Response outsider = perform(route, Actor.OUTSIDER);
                var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(resolved)
                        .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
                                .user(String.valueOf(formerAdmin)))).andReturn();
                assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
                assertThat(result.getResponse().getStatus()).as("在籍なし・ロール残存の ADMIN: %s", path)
                        .isEqualTo(outsider.status());
            }
        } finally {
            new TransactionTemplate(tm).executeWithoutResult(t -> {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", formerAdmin)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", formerAdmin).executeUpdate();
            });
        }
    }
}
