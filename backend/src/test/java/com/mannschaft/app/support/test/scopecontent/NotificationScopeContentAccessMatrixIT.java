package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationDraftEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTemplateEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableRecipientGroupEntity;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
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
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W7: 確認通知（チーム）の親チーム上限の回帰 IT（F00 §20.9 AC-0159-25）。
 *
 * <p>権限あり（ADMIN・DEPUTY_ADMIN・MEMBER）は本戦役前どおり、権限なし（在籍サポーター・ゲスト・部外者・他チーム・他組織）は
 * 部外者と同一応答。受信者一覧（全件・ページ）は従来から管理者視点が基本で、通知の公開範囲が既定（作成者と管理者）の
 * MEMBER は 403 のまま。下書きは本人分だけを返す本人資産のため上限の対象外（殿裁定 2026-12-08）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W7 notification（確認通知）の親チーム上限 回帰 IT（AC-0159-25）")
class NotificationScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String DRAFT_TITLE = "上限試練の自分の下書き";
    private static final String OTHER_USER_DRAFT_TITLE = "上限試練の他人の下書き";

    @Autowired private PlatformTransactionManager tm;

    private Long notificationId;
    private Long otherTeamNotificationId;
    private Long roleOnlyAdminId;
    private String adminDraftId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "notification.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@notification" -> String.valueOf(notificationId);
            case "@otherTeamNotification" -> String.valueOf(otherTeamNotificationId);
            case "@absent" -> "999999999";
            case "@adminDraft" -> adminDraftId;
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        notificationId = persistNotification(fx.teamId, "上限試練の確認通知");
        otherTeamNotificationId = persistNotification(fx.otherTeamId, "他チームの確認通知");
        em.persist(ConfirmableNotificationTemplateEntity.builder().scopeType(ScopeType.TEAM).scopeId(fx.teamId)
                .name("上限試練のテンプレート").title("テンプレート件名").body("本文").build());
        em.persist(ConfirmableRecipientGroupEntity.builder().scopeType(ScopeType.TEAM).scopeId(fx.teamId)
                .name("上限試練の宛先グループ").createdBy(admin).build());
        ConfirmableNotificationDraftEntity adminDraft = ConfirmableNotificationDraftEntity.builder()
                .scopeType(ScopeType.TEAM).scopeId(fx.teamId).userId(admin).title(DRAFT_TITLE).body("本文").build();
        em.persist(adminDraft);
        adminDraftId = String.valueOf(adminDraft.getId());
        em.persist(ConfirmableNotificationDraftEntity.builder().scopeType(ScopeType.TEAM).scopeId(fx.teamId)
                .userId(fx.user(Actor.PARENT_ORG_ADMIN)).title(OTHER_USER_DRAFT_TITLE).body("本文").build());
        em.flush();
    }

    private Long persistNotification(Long teamId, String title) {
        ConfirmableNotificationEntity notification = ConfirmableNotificationEntity.builder()
                .scopeType(ScopeType.TEAM).scopeId(teamId).title(title).body("本文").build();
        em.persist(notification);
        return notification.getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            em.createQuery("DELETE FROM ConfirmableNotificationEntity n WHERE n.scopeType = :type AND n.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM ConfirmableNotificationTemplateEntity n WHERE n.scopeType = :type AND n.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM ConfirmableRecipientGroupEntity g WHERE g.scopeType = :type AND g.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM ConfirmableNotificationDraftEntity d WHERE d.scopeType = :type AND d.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM ConfirmableNotificationSettingsEntity s WHERE s.scopeType = :type AND s.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            if (roleOnlyAdminId != null) {
                ScopeContentRoleOnlyAdmin.delete(em, roleOnlyAdminId);
            }
        });
    }

    private long settingsRowCount() {
        return ((Number) em.createQuery("SELECT COUNT(s) FROM ConfirmableNotificationSettingsEntity s "
                + "WHERE s.scopeType = :type AND s.scopeId = :id")
                .setParameter("type", ScopeType.TEAM).setParameter("id", fixture.teamId).getSingleResult())
                .longValue();
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: Matrix 表に確認通知（下書きを含む）の全読み取り経路が載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrder("R-notification-1", "R-notification-2", "R-notification-3",
                        "R-notification-4", "R-notification-5", "R-notification-6", "R-notification-7",
                        "R-notification-8", "R-notification-9");
    }

    @Test
    @DisplayName("AC-0159-25: 別チームの確認通知 ID を自チームの URL で引いても、不在 ID と同一応答（IDOR にならない）")
    void 別チームのIDは不在IDと同一応答() throws Exception {
        for (String path : List.of("/api/v1/teams/{teamId}/confirmable-notifications/{rid}",
                "/api/v1/teams/{teamId}/confirmable-notifications/{rid}/recipients",
                "/api/v1/teams/{teamId}/confirmable-notifications/{rid}/recipients/page")) {
            Response other = perform(new Route("R-notification-x", "GET", path, Map.of("rid", "@otherTeamNotification"),
                    Map.of()), Actor.ADMIN);
            Response absent = perform(new Route("R-notification-x", "GET", path, Map.of("rid", "@absent"), Map.of()),
                    Actor.ADMIN);
            assertThat(isRejection(other)).as("%s 別チームの ID は拒否: %s", path, other).isTrue();
            assertThat(sameAsOutsider(other, absent)).as("%s 別チームの ID は不在 ID と同一: other=%s absent=%s", path,
                    other, absent).isTrue();
            assertThat(other.body()).doesNotContain("他チームの確認通知");
        }
    }

    @Test
    @DisplayName("AC-0159-25: 受信者一覧は在籍を失い ADMIN ロールだけ残った者に全件を返さない（管理者の高速パスにも上限を重ねる）")
    void 在籍なしロール残存の管理者は受信者一覧を見られない() throws Exception {
        roleOnlyAdminId = new TransactionTemplate(tm).execute(t -> ScopeContentRoleOnlyAdmin.create(em, fixture));
        String path = "/api/v1/teams/" + fixture.teamId + "/confirmable-notifications/" + notificationId
                + "/recipients";
        Response roleOnly = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, roleOnlyAdminId);
        Response outsider = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(roleOnly, outsider)).as("在籍なし・ロール残存は部外者と同一応答: %s / %s", roleOnly, outsider)
                .isTrue();
        String pagePath = path + "/page";
        Response roleOnlyPage = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, pagePath, roleOnlyAdminId);
        assertThat(isRejection(roleOnlyPage)).as("ページ版も同じ拒否: %s", roleOnlyPage).isTrue();
    }

    @Test
    @DisplayName("AC-0159-25: 設定の取得は書き込まない（未設定なら既定値を返し、行を作らない。作成は更新時）")
    void 設定の取得は行を作らない() throws Exception {
        assertThat(settingsRowCount()).as("取得前は未設定").isZero();
        Route route = new Route("R-notification-5", "GET", "/api/v1/teams/{teamId}/confirmable-notification-settings",
                Map.of(), Map.of());
        Response response = perform(route, Actor.MEMBER);
        assertThat(response.status()).as("未設定でも既定値で 200: %s", response).isEqualTo(200);
        assertThat(response.body()).contains("senderAlertThresholdPercent");
        assertThat(settingsRowCount()).as("取得では行を作らない").isZero();
    }

    @Test
    @DisplayName("AC-0159-25: 下書きは本人分だけを返す。他人の下書きは一覧にも詳細にも出ない（上限は PR-ALIC2 で門に追加）")
    void 下書きは本人分だけで門の対象外() throws Exception {
        Route list = new Route("R-notification-9", "GET", "/api/v1/teams/{teamId}/confirmable-notifications/drafts",
                Map.of(), Map.of());
        Response own = perform(list, Actor.ADMIN);
        assertThat(own.status()).as("管理者は自分の下書き一覧を取得できる: %s", own).isEqualTo(200);
        assertThat(own.body()).contains(DRAFT_TITLE).doesNotContain(OTHER_USER_DRAFT_TITLE);
        Response member = perform(list, Actor.MEMBER);
        assertThat(member.status()).as("送信権限のない MEMBER は従来どおり 403: %s", member).isEqualTo(403);
    }

    @Test
    @DisplayName("PR-ALIC2: ロールだけ残った元管理者は下書きの一覧・詳細で部外者と同一応答（在籍の無いロールは部外者と同じ。F00 §20.2 規則 9）")
    void 元管理者は下書きで部外者と同一応答() throws Exception {
        roleOnlyAdminId = new TransactionTemplate(tm).execute(t -> ScopeContentRoleOnlyAdmin.create(em, fixture));
        for (String suffix : List.of("", "/" + adminDraftId, "/00000000-0000-7000-8000-000000000000")) {
            String path = "/api/v1/teams/" + fixture.teamId + "/confirmable-notifications/drafts" + suffix;
            Response roleOnly = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, roleOnlyAdminId);
            Response outsider = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
            assertThat(isRejection(outsider)).as("部外者は拒否 %s: %s", path, outsider).isTrue();
            assertThat(sameAsOutsider(roleOnly, outsider)).as("元管理者は部外者と同一応答 %s: %s / %s", path, roleOnly,
                    outsider).isTrue();
        }
    }
}
