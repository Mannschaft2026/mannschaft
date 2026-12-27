package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.digest.DigestScopeType;
import com.mannschaft.app.digest.DigestStatus;
import com.mannschaft.app.digest.DigestStyle;
import com.mannschaft.app.digest.entity.TimelineDigestEntity;
import com.mannschaft.app.digest.repository.TimelineDigestRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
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
import java.time.LocalDateTime;
import java.util.stream.Stream;

/**
 * CMP-261124-0159 PR-D4: タイムラインダイジェストの読み取り（設定・履歴一覧・詳細）の親チーム上限 Matrix IT
 * （F00 §20.5.2 digest 行）。
 *
 * <p>非公開チームでは ADMIN / DEPUTY_ADMIN / MEMBER だけがダイジェストを読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織は部外者と同一の応答（一覧・設定は 403 COMMON_002、詳細は不在と同じ 404 DIGEST_011）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D4 digest の親チーム上限 Matrix IT")
class DigestScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private TimelineDigestRepository digestRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long digestId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "_digest.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@digest".equals(value)) {
            return String.valueOf(digestId);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        digestId = digestRepository.save(TimelineDigestEntity.builder()
                .scopeType(DigestScopeType.TEAM).scopeId(fx.teamId)
                .periodStart(LocalDateTime.now().minusDays(7)).periodEnd(LocalDateTime.now())
                .digestStyle(DigestStyle.TEMPLATE).status(DigestStatus.GENERATED)
                .generatedTitle("上限試練のダイジェスト").generatedBody("上限試練のダイジェスト本文")
                .triggeredBy(fx.user(Actor.ADMIN)).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t ->
                em.createNativeQuery("DELETE FROM timeline_digests WHERE scope_type = 'TEAM' AND scope_id = :id")
                        .setParameter("id", fixture.teamId).executeUpdate());
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
