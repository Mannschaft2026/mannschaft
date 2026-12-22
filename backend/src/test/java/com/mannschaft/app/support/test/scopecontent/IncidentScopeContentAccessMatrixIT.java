package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * CMP-261124-0159 PR-W2: incident（インシデント一覧・詳細・コメント・カテゴリ・メンテナンススケジュール）の
 * 親チーム上限 Matrix IT（F00 §20.9）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 権限なし（SUPPORTER・GUEST・部外者・他チーム・他組織）は部外者と同一応答であること。インシデントは
 * MEMBER が報告したもの（報告者本人は一般メンバーでも詳細を見られる既存契約）で作る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W2 incident の親チーム上限 Matrix IT")
class IncidentScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private IncidentRepository incidentRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long incidentId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix_off_ledger", "incident.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return "@incident".equals(value) ? String.valueOf(incidentId) : super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        incidentId = incidentRepository.save(IncidentEntity.builder()
                .scopeType("TEAM").scopeId(fx.teamId).title("上限試練のインシデント")
                .status("REPORTED").priority("MEDIUM").isSlaBreached(false)
                .reportedBy(fx.user(Actor.MEMBER)).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM incident_comments WHERE incident_id IN "
                            + "(SELECT id FROM incidents WHERE scope_type = 'TEAM' AND scope_id = :id)")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM incidents WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
        });
    }
}
