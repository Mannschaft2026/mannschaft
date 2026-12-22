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
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W9: 募集（テンプレート・募集枠・サブカテゴリの一覧、欠席記録・ペナルティ・キャンセルポリシー、
 * 欠席免除の対象一覧・候補・監査詳細）の親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが（各経路の既存の認可どおりに）読める。
 * 在籍サポーター（是正前データ）・ゲスト・部外者・他チーム・他組織は部外者と同一応答。管理者専用の経路は、
 * 在籍を失いロールだけが残った ADMIN にも上限を AND する。</p>
 *
 * <p>R-recruitment-10（免除の監査詳細）は対象の操作データを用意しないため、認可を通る側（ADMIN）も不在の 404 になり、
 * 上限での拒否と応答が同じになる。この経路の上限は単体テスト（RecruitmentNoShowWaiverDetailFacadeTest）で、
 * 上限越えのとき詳細の問い合わせへ進まないことまで固定している。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W9 recruitment の親チーム上限 Matrix IT（AC-0159-25）")
class RecruitmentScopeContentAccessMatrixIT extends AbstractW9ScopeContentMatrixIT {

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "recruitment.yaml");
    }

    /** 欠席免除の経路（R-recruitment-8〜10）が持つ機能ゲート。テスト後に元の値へ戻す。 */
    @BeforeEach
    void enableRecruitmentFeature() {
        enableFeatures("FEATURE_RECRUITMENT_ENABLED");
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: 在籍を失いロールだけが残った ADMIN は、非公開チームの管理者専用の閲覧（欠席記録・ペナルティ・キャンセルポリシー・免除の対象一覧）を部外者と同一応答で拒否される")
    void 在籍なしロール残存の管理者は管理者専用の閲覧もできない() throws Exception {
        Long roleOnly = createRoleOnlyTeamAdmin(fixture.teamId);
        for (String path : List.of("/api/v1/scopes/TEAM/{teamId}/no-shows",
                "/api/v1/scopes/TEAM/{teamId}/penalty-settings", "/api/v1/scopes/TEAM/{teamId}/penalties",
                "/api/v1/teams/{teamId}/cancellation-policies")) {
            ScopeContentMatrixTable.Route route = adhoc(path);
            Response outsider = perform(route, Actor.OUTSIDER);
            Response roleOnlyAdmin = performAsUser(route, roleOnly);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(roleOnlyAdmin, outsider))
                    .as("%s ロールだけ残った ADMIN は部外者と同一応答: actual=%s outsider=%s", path, roleOnlyAdmin, outsider)
                    .isTrue();
            assertThat(perform(route, Actor.ADMIN).status()).as("%s 対照（在籍のある ADMIN）", path).isEqualTo(200);
        }
        // 対照: 公開チームならロールだけの ADMIN は従来どおり通る（公開チームの結果は本戦役前と同一）
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(performAsUser(adhoc("/api/v1/scopes/TEAM/{teamId}/penalties"), roleOnly).status())
                .as("公開チームでは従来どおり 200").isEqualTo(200);
    }

    @Test
    @DisplayName("AC-0159-25: 免除の対象一覧（SYSTEM_ADMIN は従来どおり 200）。ロールだけの ADMIN は非公開チームで 403")
    void 免除の対象一覧はシステム管理者は従来どおり() throws Exception {
        ScopeContentMatrixTable.Route anchors = adhoc("/api/v1/scopes/TEAM/{teamId}/no-show-waiver-anchors");
        assertThat(perform(anchors, Actor.SYSTEM_ADMIN).status()).as("SYSTEM_ADMIN は従来どおり 200").isEqualTo(200);
        Long roleOnly = createRoleOnlyTeamAdmin(fixture.teamId);
        Response outsider = perform(anchors, Actor.OUTSIDER);
        assertThat(sameAsOutsider(performAsUser(anchors, roleOnly), outsider))
                .as("ロールだけ残った ADMIN は部外者と同一応答").isTrue();
    }

    @Test
    @DisplayName("F00 §20.2 規則 6: 非所属の SYSTEM_ADMIN は、従来どおり在籍が要るテンプレート・募集枠・サブカテゴリの一覧を取れない（部外者と同一応答）")
    void 非所属のシステム管理者の従来の結果は変わらない() throws Exception {
        for (String path : List.of("/api/v1/teams/{teamId}/recruitment-templates",
                "/api/v1/teams/{teamId}/recruitment-listings", "/api/v1/teams/{teamId}/recruitment-subcategories")) {
            ScopeContentMatrixTable.Route route = adhoc(path);
            Response outsider = perform(route, Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否", path).isTrue();
            assertThat(sameAsOutsider(perform(route, Actor.SYSTEM_ADMIN), outsider))
                    .as("%s SYSTEM_ADMIN も従来どおり同一応答", path).isTrue();
        }
    }
}
