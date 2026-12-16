package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateEntity;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W9: 大会（参加者向け連絡スペース・チームの大会履歴と通算成績・エントリーテンプレート・リーグ移籍）の
 * 親チーム上限 Matrix IT（F00 §20.9 AC-0159-25 への寄与）。
 *
 * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）では ADMIN / DEPUTY_ADMIN / MEMBER だけが読める。在籍サポーター（是正前データ）・
 * ゲスト・部外者・他チーム・他組織は部外者と同一応答。エントリーテンプレートは、従来通っていた主催組織の管理者にも
 * 非公開チームの上限を AND する（親組織の管理者も部外者と同一応答）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W9 tournament の親チーム上限 Matrix IT（AC-0159-25）")
class TournamentScopeContentAccessMatrixIT extends AbstractW9ScopeContentMatrixIT {

    private static final String TEMPLATE_NAME = "上限試練のテンプレート";

    @Autowired private TournamentEntryTemplateRepository templateRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long tournamentId;
    private UUID templateId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "tournament.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@teamSlug" -> fixture.teamSlug;
            case "@tournament" -> String.valueOf(tournamentId);
            case "@template" -> templateId.toString();
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        String tag = UUID.randomUUID().toString().substring(0, 8);
        // 大会・部門・参加チーム（列は ParticipantContactSpaceFixture と同一。CI で通っている INSERT）
        em.createNativeQuery("INSERT INTO tournaments (organization_id, name, format, sport, "
                        + "win_points, draw_points, loss_points, has_draw, has_sets, "
                        + "has_extra_time, has_penalties, score_unit_label, league_round_type, "
                        + "knockout_legs, visibility, status, version, created_by, created_at, updated_at) "
                        + "VALUES (:orgId, :name, 'LEAGUE', 'SOCCER', 3, 1, 0, 1, 0, 0, 0, '点', 'SINGLE', "
                        + "1, 'PUBLIC', 'OPEN', 0, :createdBy, NOW(), NOW())")
                .setParameter("orgId", fx.parentOrgId).setParameter("name", "w9大会" + tag)
                .setParameter("createdBy", admin).executeUpdate();
        tournamentId = ((Number) em.createNativeQuery("SELECT id FROM tournaments WHERE name = :name")
                .setParameter("name", "w9大会" + tag).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO tournament_divisions (tournament_id, name, level, promotion_slots, "
                        + "relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at) "
                        + "VALUES (:tid, :name, 1, 0, 0, 0, 0, NOW(), NOW())")
                .setParameter("tid", tournamentId).setParameter("name", "w9部門" + tag).executeUpdate();
        Long divisionId = ((Number) em.createNativeQuery("SELECT id FROM tournament_divisions WHERE name = :name")
                .setParameter("name", "w9部門" + tag).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO tournament_participants (division_id, team_id, status, joined_at) "
                        + "VALUES (:divId, :teamId, 'REGISTERED', NOW())")
                .setParameter("divId", divisionId).setParameter("teamId", fx.teamId).executeUpdate();
        // エントリーテンプレート（Entity 経由。createdAt / updatedAt は @PrePersist、sortOrder は builder 既定値）
        templateId = templateRepository.save(TournamentEntryTemplateEntity.builder()
                .teamId(fx.teamId).name(TEMPLATE_NAME).createdBy(admin).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM tournament_entry_templates WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM tournament_participants WHERE team_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM tournament_divisions WHERE tournament_id IN "
                            + "(SELECT id FROM tournaments WHERE organization_id = :org)")
                    .setParameter("org", fixture.parentOrgId).executeUpdate();
            em.createNativeQuery("DELETE FROM tournaments WHERE organization_id = :org")
                    .setParameter("org", fixture.parentOrgId).executeUpdate();
        });
    }

    /**
     * 公開チームでは在籍サポーターの結果が本戦役前と同一。基底の {@code publicTeamSupporterKeepsAccess} は MEMBER が ALLOW の
     * 全経路でサポーターの 2xx を求めるが、リーグ移籍（R-tournament-6）は従来から「MEMBER 以上」（{@code hasRoleOrAbove(MEMBER)}。
     * 在籍サポーターは公開チームでも 403 TOUR_041。W9 前の origin/main で {@code LeagueTransferService#requireTeamMember} は
     * 同一で、W9 は公開側のチームの結果を変えていない）のため、この経路だけは従来どおりの 403 TOUR_041 を固定する。
     */
    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        List<DynamicTest> tests = new java.util.ArrayList<>();
        for (ScopeContentMatrixTable.Route route : table.routes()) {
            if (!"ALLOW".equals(route.expectationOf(ScopeContentMatrixTable.Viewer.MEMBER))) {
                continue;
            }
            tests.add(DynamicTest.dynamicTest("公開チーム " + route.id() + " SUPPORTER は本戦役前どおり", () -> {
                Response actual = perform(route, Actor.SUPPORTER);
                if ("R-tournament-6".equals(route.id())) {
                    assertThat(actual.status()).as("従来どおり MEMBER 未満は 403: %s", actual).isEqualTo(403);
                    assertThat(actual.code()).isEqualTo("TOUR_041");
                } else {
                    assertThat(actual.status()).as("%s 公開チームのサポーター: %s", route.id(), actual).isBetween(200, 299);
                }
            }));
        }
        return tests.stream();
    }

    @Test
    @DisplayName("AC-0159-25: エントリーテンプレートは、主催組織（親組織）の管理者にも非公開チームの上限を AND し、部外者と同一応答。テンプレートの中身を返さない")
    void 親組織の管理者は非公開チームのテンプレートを読めない() throws Exception {
        for (String path : List.of("/api/v1/organizations/{orgId}/teams/{teamId}/entry-templates",
                "/api/v1/organizations/{orgId}/teams/{teamId}/entry-templates/" + templateId)) {
            ScopeContentMatrixTable.Route route = adhoc(path);
            Response outsider = perform(route, Actor.OUTSIDER);
            Response parentOrgAdmin = perform(route, Actor.PARENT_ORG_ADMIN);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(parentOrgAdmin, outsider))
                    .as("%s 親組織の管理者は部外者と同一応答: actual=%s outsider=%s", path, parentOrgAdmin, outsider).isTrue();
            assertThat(parentOrgAdmin.body()).doesNotContain(TEMPLATE_NAME);
            // 対照: チームの MEMBER は従来どおり読める
            assertThat(perform(route, Actor.MEMBER).status()).as("%s 対照（MEMBER）", path).isEqualTo(200);
        }
        // 公開チームでは親組織の管理者は従来どおり読める（公開チームの結果は本戦役前と同一）
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(perform(adhoc("/api/v1/organizations/{orgId}/teams/{teamId}/entry-templates"),
                Actor.PARENT_ORG_ADMIN).status()).as("公開チームでは親組織の管理者は従来どおり 200").isEqualTo(200);
    }

    @Test
    @DisplayName("AC-0159-25: チームの大会履歴・通算成績は、公開側のチームでは従来どおり部外者にも見え、非公開チームでは正式メンバー未満に見えない（公開チーム回帰）")
    void 大会履歴と通算成績は公開チームでは従来どおり() throws Exception {
        List<ScopeContentMatrixTable.Route> routes = List.of(adhoc("/api/v1/teams/{slug}/tournament-history"),
                adhoc("/api/v1/teams/{slug}/tournament-stats"));
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        for (ScopeContentMatrixTable.Route route : routes) {
            for (Actor actor : cappedActors()) {
                assertThat(perform(route, actor).status()).as("公開チーム %s は %s にも従来どおり 200", route.path(), actor)
                        .isEqualTo(200);
            }
        }
        setTeamVisibility("MEMBERS_AND_ABOVE");
        for (ScopeContentMatrixTable.Route route : routes) {
            Response outsider = perform(route, Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("非公開チーム %s は部外者を拒否", route.path()).isTrue();
            // Z-C1: main #5590 が StandingsController に足した SYSTEM_ADMIN の上限免除を撤去。非所属の SYSTEM_ADMIN は部外者と同一応答。
            Response sysAdmin = perform(route, Actor.SYSTEM_ADMIN);
            assertThat(sameAsOutsider(sysAdmin, outsider))
                    .as("%s 非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", route.path(), sysAdmin, outsider)
                    .isTrue();
            assertThat(objectMapper.readTree(sysAdmin.body())).as("%s 本文も部外者と完全一致", route.path())
                    .isEqualTo(objectMapper.readTree(outsider.body()));
        }
    }

    @Test
    @DisplayName("AC-0159-25: 在籍を失いロールだけが残った ADMIN は、非公開チームのリーグ移籍を部外者と同一応答で拒否される（Z-C1: 非所属の SYSTEM_ADMIN も同一応答）")
    void 在籍なしロール残存の管理者はリーグ移籍を読めない() throws Exception {
        ScopeContentMatrixTable.Route route = adhoc("/api/v1/teams/{teamId}/league-transfers");
        Long roleOnly = createRoleOnlyTeamAdmin(fixture.teamId);
        Response outsider = perform(route, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(performAsUser(route, roleOnly), outsider))
                .as("ロールだけ残った ADMIN は部外者と同一応答").isTrue();
        // Z-C1: main #5590 が TeamLeagueTransferController に足した SYSTEM_ADMIN の上限免除を撤去。非所属の SYSTEM_ADMIN は部外者と同一応答。
        Response sysAdmin = perform(route, Actor.SYSTEM_ADMIN);
        assertThat(sameAsOutsider(sysAdmin, outsider))
                .as("非所属の SYSTEM_ADMIN は部外者と同一応答: actual=%s outsider=%s", sysAdmin, outsider).isTrue();
        assertThat(objectMapper.readTree(sysAdmin.body())).as("本文も部外者と完全一致")
                .isEqualTo(objectMapper.readTree(outsider.body()));
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(performAsUser(route, roleOnly).status()).as("公開チームでは従来どおり 200").isEqualTo(200);
    }

    @Test
    @DisplayName("AC-0159-25: 連絡スペースの上限越え（在籍サポーター）は、チーム不在と同一の応答（TOUR_029）")
    void 連絡スペースの上限越えは不在と同一応答() throws Exception {
        ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("adhoc", "GET",
                "/api/v1/teams/{teamSlug}/tournaments/{tournamentId}/contact-spaces",
                java.util.Map.of("teamSlug", "@teamSlug", "tournamentId", "@tournament"), java.util.Map.of());
        ScopeContentMatrixTable.Route absentTeam = new ScopeContentMatrixTable.Route("adhoc", "GET",
                "/api/v1/teams/{teamSlug}/tournaments/{tournamentId}/contact-spaces",
                java.util.Map.of("teamSlug", "w9-absent-team", "tournamentId", "@tournament"), java.util.Map.of());
        Response capped = perform(route, Actor.SUPPORTER);
        Response absent = perform(absentTeam, Actor.SUPPORTER);
        assertThat(isRejection(absent)).as("不在チームは拒否: %s", absent).isTrue();
        assertThat(sameAsOutsider(capped, absent)).as("上限越えの在籍サポーターはチーム不在と同一応答: capped=%s absent=%s",
                capped, absent).isTrue();
        // 対照: 公開チームなら在籍サポーターは従来どおり 200
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        assertThat(perform(route, Actor.SUPPORTER).status()).as("公開チームでは従来どおり 200").isEqualTo(200);
    }
}
