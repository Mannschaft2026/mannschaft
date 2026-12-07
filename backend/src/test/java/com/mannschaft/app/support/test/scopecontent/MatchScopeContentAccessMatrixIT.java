package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.match.domain.HomeAway;
import com.mannschaft.app.match.domain.MatchKind;
import com.mannschaft.app.match.domain.MatchStatus;
import com.mannschaft.app.match.domain.Sport;
import com.mannschaft.app.match.domain.StateModel;
import com.mannschaft.app.match.entity.MatchEntity;
import com.mannschaft.app.match.repository.MatchRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * CMP-261124-0159 PR-D4: 試合記録（詳細・一覧・入口の解決・イベント・出場記録）と試合統計の親チーム上限 Matrix IT
 * （F00 §20.5.2 match 行）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが試合の中身を読める。
 * 在籍サポーター（是正前データ）・ゲスト・部外者・他チーム・他組織は部外者と同一応答
 * （詳細系は不在の試合と同一の 404 MATCH_001、スコープ単位は 403）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D4 match の親チーム上限 Matrix IT")
class MatchScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private MatchRepository matchRepository;
    @Autowired private PlatformTransactionManager tm;

    /** 組織配下のパス（/organizations/{orgId}/teams/{teamId}/...）用の試合（主催組織あり）。 */
    private UUID matchId;
    /** チーム単体のパス（/teams/{teamId}/...）用の試合（主催組織なし）。 */
    private UUID teamMatchId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "match.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@match" -> matchId.toString();
            case "@teamMatch" -> teamMatchId.toString();
            case "@target" -> String.valueOf(fixture.user(Actor.ADMIN));
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        matchId = matchRepository.save(MatchEntity.builder()
                .organizationId(fx.parentOrgId).teamId(fx.teamId).sport(Sport.SOCCER)
                .stateModel(StateModel.CONTINUOUS_TIME).kind(MatchKind.FRIENDLY).homeAway(HomeAway.HOME)
                .opponentName("上限試練の対戦相手").kickoffAt(LocalDateTime.now().minusDays(1)).durationMinutes(90)
                .status(MatchStatus.IN_PROGRESS).hasScorekeeper(false).createdBy(admin).build()).getId();
        teamMatchId = matchRepository.save(MatchEntity.builder()
                .teamId(fx.teamId).sport(Sport.SOCCER)
                .stateModel(StateModel.CONTINUOUS_TIME).kind(MatchKind.FRIENDLY).homeAway(HomeAway.HOME)
                .opponentName("上限試練の対戦相手（チーム単体）").kickoffAt(LocalDateTime.now().minusDays(2))
                .durationMinutes(90).status(MatchStatus.IN_PROGRESS).hasScorekeeper(false).createdBy(admin).build())
                .getId();
        // 他者の個人統計: 対象者（ADMIN）の公開設定 ON（上限が無ければチームの在籍者なら誰でも見える状態にする）
        em.createNativeQuery("UPDATE users SET public_profile_enabled = TRUE WHERE id = :id")
                .setParameter("id", admin).executeUpdate();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t ->
                em.createNativeQuery("DELETE FROM matches WHERE team_id = :id")
                        .setParameter("id", fixture.teamId).executeUpdate());
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @org.junit.jupiter.api.Test
    @DisplayName("CMP-261124-0159: 非所属の SYSTEM_ADMIN は非公開チームの試合一覧・チーム統計を取れない（部外者と同一応答。SYSTEM_ADMIN を特別扱いしない）")
    void 非所属のシステム管理者は取れない() throws Exception {
        for (String path : java.util.List.of("/api/v1/organizations/{orgId}/teams/{teamId}/match-stats",
                "/api/v1/organizations/{orgId}/teams/{teamId}/matches", "/api/v1/teams/{teamId}/matches")) {
            ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET", path,
                    java.util.Map.of(), java.util.Map.of());
            Response outsider = perform(route, Actor.OUTSIDER);
            Response sysAdmin = perform(route, Actor.SYSTEM_ADMIN);
            org.assertj.core.api.Assertions.assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider)
                    .isTrue();
            org.assertj.core.api.Assertions.assertThat(sameAsOutsider(sysAdmin, outsider))
                    .as("%s 非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", path, sysAdmin, outsider)
                    .isTrue();
        }
    }

    @org.junit.jupiter.api.Test
    @DisplayName("CMP-261124-0159: 主催組織だけに所属する閲覧者（親組織の管理者）は、非公開チームが記録主体の試合を読めない（不在と同一応答）")
    void 主催組織だけの所属者は非公開チームの試合を読めない() throws Exception {
        for (String path : java.util.List.of("/api/v1/organizations/{orgId}/teams/{teamId}/matches/" + matchId,
                "/api/v1/teams/{teamId}/matches/" + matchId + "/events")) {
            ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET", path,
                    java.util.Map.of(), java.util.Map.of());
            Response outsider = perform(route, Actor.OUTSIDER);
            Response parentOrgAdmin = perform(route, Actor.PARENT_ORG_ADMIN);
            org.assertj.core.api.Assertions.assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider)
                    .isTrue();
            org.assertj.core.api.Assertions.assertThat(sameAsOutsider(parentOrgAdmin, outsider))
                    .as("%s 主催組織だけの所属者は部外者と同一応答: actual=%s outsider=%s", path, parentOrgAdmin, outsider)
                    .isTrue();
            org.assertj.core.api.Assertions.assertThat(parentOrgAdmin.body()).doesNotContain("上限試練の対戦相手");
        }
    }
}
