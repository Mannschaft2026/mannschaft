package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourceType;
import com.mannschaft.app.social.announcement.AnnouncementVisibility;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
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
import java.util.List;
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

    /** お知らせ本文プレビューの経路（実在するお知らせを引く）。 */
    private static final String PREVIEW_PATH = "/api/v1/teams/{teamId}/announcements/{feedId}/preview";

    @Autowired private PlatformTransactionManager socialTransactionManager;

    private Long feedId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "social.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        seedAdminDefaultPermission("MANAGE_FRIEND_TEAMS");
        seedRoleOnlyAdmin(fx);
        // お知らせ本文プレビュー（R-social-2）の対象: 非公開チームの掲示板スレッドを元にした実在するお知らせ。
        // 公開範囲は SUPPORTERS_AND_ABOVE（公開チームに切り替えたときに在籍サポーターも読める＝公開チーム回帰の対照）。
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM).scopeId(fx.teamId)
                .authorId(fx.user(Actor.ADMIN)).title("W10 お知らせ元スレッド").body("W10 お知らせ本文（権限なしに見せてはならない）")
                .build();
        em.persist(thread);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.TEAM)
                .scopeId(fx.teamId).sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(thread.getId())
                .authorId(fx.user(Actor.ADMIN)).titleCache("W10 お知らせ").excerptCache("W10 抜粋")
                .visibility(AnnouncementVisibility.SUPPORTERS_AND_ABOVE).build();
        em.persist(feed);
        em.flush();
        feedId = feed.getId();
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@feed".equals(value)) {
            return String.valueOf(feedId);
        }
        return super.resolveParam(name, value);
    }

    /** 作成したお知らせと元スレッドだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededAnnouncement() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(socialTransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM announcement_feeds WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM bulletin_threads WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("お知らせ本文プレビュー: 実在するお知らせを、上限を越える閲覧者には不在 ID と同一応答で返す（存在を判別させない）")
    void 上限越えには実在するお知らせも不在IDと同一応答() throws Exception {
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER,
                Actor.OTHER_ORG_MEMBER, Actor.PARENT_ORG_ADMIN)) {
            assertOtherTeamIdIsConcealed(PREVIEW_PATH, "feedId", String.valueOf(feedId), actor);
        }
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
