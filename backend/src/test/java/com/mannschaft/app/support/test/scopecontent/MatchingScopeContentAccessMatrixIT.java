package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W9: マッチング（推薦通知設定・キャンセル履歴・自チームの応募一覧・募集一覧・レビュー一覧・
 * テンプレート・NG チーム）の親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織は部外者と同一応答。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W9 matching の親チーム上限 Matrix IT（AC-0159-25）")
class MatchingScopeContentAccessMatrixIT extends AbstractW9ScopeContentMatrixIT {

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "matching.yaml");
    }

    /** 自チームの応募一覧（R-matching-3）だけが持つ機能ゲート。テスト後に元の値へ戻す。 */
    @BeforeEach
    void enableMatchingFeature() {
        enableFeatures("FEATURE_MATCHING_ENABLED");
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: チームのレビュー一覧は、公開側のチームでは従来どおり部外者にも見え、非公開チームでは正式メンバー未満に見えない（公開チーム回帰）")
    void レビュー一覧は公開チームでは従来どおり() throws Exception {
        ScopeContentMatrixTable.Route reviews = adhoc("/api/v1/teams/{teamId}/matching/reviews");
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        for (Actor actor : cappedActors()) {
            assertThat(perform(reviews, actor).status()).as("公開チームのレビュー一覧は %s にも従来どおり 200", actor)
                    .isEqualTo(200);
        }
        setTeamVisibility("MEMBERS_AND_ABOVE");
        Response outsider = perform(reviews, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("非公開チームでは部外者を拒否: %s", outsider).isTrue();
        assertThat(perform(reviews, Actor.MEMBER).status()).as("非公開チームでも MEMBER は 200").isEqualTo(200);
    }

    @Test
    @DisplayName("§3.6（戦役 Z-A PR3）: 非所属の SYSTEM_ADMIN はテンプレート一覧・NG チーム一覧を部外者と同一応答で拒否される（状態・エラーコード・本文まで一致）")
    void 非所属のシステム管理者は部外者と同一() throws Exception {
        // main #5590 の canAccessScopeContentOrSystemAdmin（SYSTEM_ADMIN の無条件通過）を Z-A PR3 で撤去し、
        // canAccessScopeContent へ一本化した。SYSTEM_ADMIN はチーム・組織に入らない運用管理専用（マスター決定 2026-12-11）。
        for (String path : java.util.List.of("/api/v1/teams/{teamId}/matching/templates",
                "/api/v1/teams/{teamId}/matching/ng-teams")) {
            Response outsider = perform(adhoc(path), Actor.OUTSIDER);
            Response sysAdmin = perform(adhoc(path), Actor.SYSTEM_ADMIN);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(sysAdmin, outsider))
                    .as("%s 非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", path, sysAdmin, outsider)
                    .isTrue();
            assertThat(objectMapper.readTree(sysAdmin.body())).as("%s 本文も部外者と完全一致", path)
                    .isEqualTo(objectMapper.readTree(outsider.body()));
        }
    }

    @Test
    @DisplayName("SYSTEM_ADMIN のチームのレビュー一覧は MatchReviewController の個別の上限免除が残るため本 PR では 200 のまま（Z-C 第1陣で撤去）")
    void システム管理者のレビュー一覧は後続の陣まで従来どおり() throws Exception {
        assertThat(perform(adhoc("/api/v1/teams/{teamId}/matching/reviews"), Actor.SYSTEM_ADMIN).status())
                .as("SYSTEM_ADMIN は後続の陣まで 200").isEqualTo(200);
    }
}
