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
 * CMP-261124-0159 PR-W10: social（お知らせ・告知範囲テンプレート・フレンド）の親チーム上限 Matrix IT（F00 §20.5.2 social 行・AC-0159-97）。
 *
 * <p>表: {@code scope_content_matrix/social.yaml}。非公開チームでは ADMIN / DEPUTY_ADMIN / MEMBER だけが既存の認可どおりに読め、
 * 在籍サポーター・GUEST・部外者・他チーム・他組織・ロールだけ残った元管理者・親組織 ADMIN は部外者と同一応答
 * （status・error.code・error.message の完全一致）。公開チームでは在籍サポーターの結果が本戦役前と同一。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W10 social の親チーム上限 Matrix IT")
class SocialScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    /** 門（ロールだけで通る経路を含む）で上限を掛けた経路。お知らせ一覧（R-social-1）は既存の Resolver のため除く。 */
    private static final Set<String> GATE_ROUTES = Set.of("R-social-2", "R-social-3", "R-social-4", "R-social-5",
            "R-social-6", "R-social-7", "R-social-8", "R-social-9", "R-social-10");

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "social.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedAdminDefaultPermission("MANAGE_FRIEND_TEAMS");
        seedRoleOnlyAdmin(fx);
    }

    @Test
    @DisplayName("V-0159-97-1: social の全読み取り経路（経路台帳 R-social-1〜10。告知範囲テンプレート一覧 R-social-3 を含む）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(Set.of(
                "R-social-1", "R-social-2", "R-social-3", "R-social-4", "R-social-5", "R-social-6", "R-social-7",
                "R-social-8", "R-social-9", "R-social-10"));
    }

    @TestFactory
    @DisplayName("V-0159-97-3: ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答（告知範囲テンプレート・フレンド・お知らせ本文）")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(GATE_ROUTES);
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
