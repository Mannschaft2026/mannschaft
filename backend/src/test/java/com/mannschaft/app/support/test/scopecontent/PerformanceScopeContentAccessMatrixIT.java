package com.mannschaft.app.support.test.scopecontent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/**
 * CMP-261124-0159 PR-W6: パフォーマンス管理（指標・連携可能フィールド・記録エクスポート・チーム統計・メンバー成績・
 * スケジュール／活動記録の紐付け成績）の親チーム上限 Matrix IT（F00 §20.5.2 performance 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織・在籍を失って ADMIN ロールだけ残った人は、部外者と同一の 403（COMMON_002）。
 * 指標一覧・連携可能フィールドは PerformanceMetricService が凍結ストアの署名キーに載るため、門をコントローラーで通す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W6 performance の親チーム上限 Matrix IT")
class PerformanceScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "performance.yaml");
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
