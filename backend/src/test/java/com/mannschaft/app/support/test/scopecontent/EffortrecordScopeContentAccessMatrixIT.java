package com.mannschaft.app.support.test.scopecontent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/**
 * CMP-261124-0159 PR-D4: 頑張り記録のチーム共有投影（一覧・詳細・定義候補・指標設定）の親チーム上限 Matrix IT
 * （F00 §20.5.2 effortrecord 行）。
 *
 * <p>非公開チームでは ADMIN / DEPUTY_ADMIN / MEMBER だけが共有投影を読める。在籍サポーター（是正前データ）・ゲスト・
 * 部外者・他チーム・他組織は部外者と同一の 403（COMMON_002）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D4 effortrecord の親チーム上限 Matrix IT")
class EffortrecordScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "effortrecord.yaml");
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
