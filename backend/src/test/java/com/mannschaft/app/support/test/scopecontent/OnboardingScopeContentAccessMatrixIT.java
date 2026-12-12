package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-Z2: チームのオンボーディング（onboarding）の親チーム上限 Matrix IT（AC-0159-25 への寄与）。
 *
 * <p>表（{@code onboarding.yaml}）は管理者専用の読み取り 2 経路（メンバーの進捗一覧・テンプレート一覧）。従来は
 * {@code checkAdminOrAbove} だけで守られており、在籍を失ってロールだけ残った元管理者が非公開チームのメンバーの進捗を読めた。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z2 onboarding の親チーム上限 Matrix IT")
class OnboardingScopeContentAccessMatrixIT extends AbstractScopeContentStaleAdminMatrixIT {

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "onboarding.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedStaleAdmin(fx);
    }

    @Test
    @DisplayName("onboarding の全読み取り経路（経路台帳 R-onboarding-1〜2）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-onboarding-1", "R-onboarding-2"));
    }

    @Test
    @DisplayName("在籍なし・ロール残存の元管理者（user_roles の ADMIN だけ）は、非公開チームの 2 経路で部外者と同一応答")
    void 在籍なしロール残存の管理者() throws Exception {
        for (Route route : ScopeContentMatrixTable.load(matrixFile()).routes()) {
            Response outsider = perform(route, Actor.OUTSIDER);
            Response stale = performAsUser(route, staleAdminId);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
            assertThat(sameAsOutsider(stale, outsider))
                    .as("%s 在籍なし・ロール残存の ADMIN は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("SYSTEM_ADMIN（閲覧者本人の読み取り・区分 (a)）の結果は、非公開チームでも公開チームのときと同一（本戦役前どおり）")
    void SYSTEM_ADMINの既存挙動は変えない() throws Exception {
        for (Route route : ScopeContentMatrixTable.load(matrixFile()).routes()) {
            Response capped = perform(route, Actor.SYSTEM_ADMIN);
            setTeamVisibility("SUPPORTERS_AND_ABOVE");
            try {
                Response open = perform(route, Actor.SYSTEM_ADMIN);
                assertThat(sameAsOutsider(capped, open))
                        .as("%s SYSTEM_ADMIN は非公開でも公開中と同一応答: private=%s public=%s", route.id(), capped, open)
                        .isTrue();
            } finally {
                setTeamVisibility("MEMBERS_AND_ABOVE");
            }
        }
    }
}
