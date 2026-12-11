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
    @DisplayName("F00 §20.2 規則 6: SYSTEM_ADMIN の従来の成否は変えない（チームのレビュー一覧・テンプレート一覧は従来どおり 200）")
    void システム管理者の従来の結果は変わらない() throws Exception {
        for (String path : java.util.List.of("/api/v1/teams/{teamId}/matching/reviews",
                "/api/v1/teams/{teamId}/matching/templates", "/api/v1/teams/{teamId}/matching/ng-teams")) {
            assertThat(perform(adhoc(path), Actor.SYSTEM_ADMIN).status()).as("%s SYSTEM_ADMIN は従来どおり 200", path)
                    .isEqualTo(200);
        }
    }
}
