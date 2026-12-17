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
 * CMP-261124-0159 PR-ALIC-BE: 「対象外」から「門」に分類し直した管理者向けの読み取り経路の親チーム上限 Matrix IT（F00 §20.5.1）。
 *
 * <p>表: {@code scope_content_matrix/alicization_be.yaml}。参加申請一覧・ブログ設定・委譲打診・再招待依頼は、管理者の判定が
 * {@code user_roles} だけを見ていたため、非公開チームで在籍を失ってロールだけが残った元管理者に中身を返していた（アリシゼーション ALIC-1・2）。
 * 非公開チームでは正式メンバー以上だけが既存の認可どおり読め、在籍サポーター・ゲスト・部外者・他チーム・他組織・ロールだけ残った元管理者・
 * 非在籍の親組織 ADMIN は部外者と同一応答。新しく上限を付けた入口なので docs/security/03 §3.6 に従い SYSTEM_ADMIN も免除しない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-ALIC-BE 管理者向け読み取り経路の親チーム上限 Matrix IT")
class AlicizationBeScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    private static final Set<String> ROUTES = Set.of("R-joinrequest-1", "R-cms-1", "R-role-1", "R-role-2");

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "alicization_be.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedRoleOnlyAdmin(fx);
    }

    @Test
    @DisplayName("PR-ALIC-BE で門に分類し直した経路（経路台帳の 4 行）が Matrix 表に載っている")
    void 表に経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(ROUTES);
    }

    @TestFactory
    @DisplayName("ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(ROUTES);
    }
}
