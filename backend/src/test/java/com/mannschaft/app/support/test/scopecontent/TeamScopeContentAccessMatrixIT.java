package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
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
import java.util.Map;

/**
 * CMP-261124-0159 PR-W10: team（チーム本体・メンバー・サポーター・招待・権限グループ・ブロック・拡張プロフィール・加盟の一覧・
 * シフト設定）の親チーム上限 Matrix IT（F00 §20.5.2 team 行）。
 *
 * <p>表: {@code scope_content_matrix/team.yaml}。管理者向けの読み取り（ADMIN / DEPUTY_ADMIN・加盟操作の権限）はロールだけで通るため、
 * 在籍を失ってロールだけ残った元管理者にも上限を AND して部外者と同一応答にする。チーム本体・メンバー一覧・所属組織・フォロワー・
 * 拡張プロフィールは既存の Resolver（TEAM の可視性ラダー）で上限が掛かることを回帰として固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W10 team の親チーム上限 Matrix IT")
class TeamScopeContentAccessMatrixIT extends AbstractW10ScopeContentMatrixIT {

    /** 門で上限を掛けた経路（管理者向け・加盟の一覧・シフト設定）。Resolver の経路は除く。 */
    private static final Set<String> GATE_ROUTES = Set.of("R-team-2", "R-team-4", "R-team-8", "R-team-9", "R-team-10",
            "R-team-11", "R-team-17", "R-team-18", "R-team-19", "R-team-20");

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "team.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@slug".equals(value)) {
            return fixture.teamSlug;
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedAdminDefaultPermission("MANAGE_ORG_AFFILIATION");
        seedRoleOnlyAdmin(fx);
    }

    @Test
    @DisplayName("team の読み取り経路（経路台帳 R-team-1〜20 のうち本人の状態だけを返す R-team-3・R-team-6 を除く）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids()).containsExactlyInAnyOrderElementsOf(Set.of(
                "R-team-1", "R-team-2", "R-team-4", "R-team-5", "R-team-7", "R-team-8", "R-team-9", "R-team-10",
                "R-team-11", "R-team-12", "R-team-13", "R-team-14", "R-team-15", "R-team-16", "R-team-17",
                "R-team-18", "R-team-19", "R-team-20"));
    }

    @TestFactory
    @DisplayName("V-0159-109-4: ロールだけ残った元管理者・非在籍の親組織 ADMIN は部外者と同一応答（管理者向け・加盟の一覧・シフト設定）")
    Stream<DynamicTest> ロールだけ残った元管理者と親組織ADMINは部外者と同一() {
        return roleOnlyAdminAndParentOrgAdminAreOutsiders(GATE_ROUTES);
    }

    @Test
    @DisplayName("本人の状態だけを返す経路（フォロー申請状態・自分の有効権限）は対象外: 部外者にもチームの中身を返さない")
    void 本人の状態だけを返す経路は対象外() throws Exception {
        Response followStatus = perform(new Route("R-team-3", "GET", "/api/v1/teams/{slug}/follow/status", Map.of(),
                Map.of()), Actor.OUTSIDER);
        assertThat(followStatus.status()).as("フォロー申請状態は本人の状態: %s", followStatus).isEqualTo(200);
        Response permissions = perform(new Route("R-team-6", "GET", "/api/v1/teams/{slug}/me/permissions", Map.of(),
                Map.of()), Actor.OUTSIDER);
        assertThat(permissions.status()).as("自分の有効権限は本人の状態: %s", permissions).isEqualTo(200);
        JsonNode data = objectMapper.readTree(permissions.body()).path("data");
        assertThat(data.path("roleName").isNull() || data.path("roleName").isMissingNode())
                .as("部外者のロールは無い: %s", permissions.body()).isTrue();
        assertThat(data.path("permissions").size()).as("部外者の権限は空").isZero();
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
