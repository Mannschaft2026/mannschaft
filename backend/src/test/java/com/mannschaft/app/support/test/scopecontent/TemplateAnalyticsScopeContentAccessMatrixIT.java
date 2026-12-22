package com.mannschaft.app.support.test.scopecontent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W10: template（チームの機能表示設定・モジュール）と analytics（チームのアクセス解析）の親チーム上限 Matrix IT
 * （F00 §20.5.2 template・analytics 行）。
 *
 * <p>表: {@code scope_content_matrix/template_analytics.yaml}。非公開チームでは正式メンバー以上だけが既存どおり読め、
 * それ以外は部外者と同一応答（アクセス解析は非メンバーと同じ 404 TEAMANALYTICS_001）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W10 template・analytics の親チーム上限 Matrix IT")
class TemplateAnalyticsScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "template_analytics.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedRoleOnlyAdmin(fx);
    }

    @Test
    @DisplayName("template・analytics の全読み取り経路（経路台帳 R-template-1〜3・R-analytics-1）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(Set.of(
                "R-template-1", "R-template-2", "R-template-3", "R-analytics-1"));
    }

    @TestFactory
    @DisplayName("ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(Set.of("R-template-1", "R-template-2", "R-template-3",
                "R-analytics-1"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
