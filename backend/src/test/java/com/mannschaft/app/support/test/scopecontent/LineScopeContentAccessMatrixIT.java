package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.line.MessageDirection;
import com.mannschaft.app.line.LineMessageType;
import com.mannschaft.app.line.ScopeType;
import com.mannschaft.app.line.SnsProvider;
import com.mannschaft.app.line.entity.LineBotConfigEntity;
import com.mannschaft.app.line.entity.LineMessageLogEntity;
import com.mannschaft.app.line.entity.SnsFeedConfigEntity;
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
 * CMP-261124-0159 PR-W7: LINE 連携・SNS フィード設定（チーム）の親チーム上限の回帰 IT（F00 §20.9 AC-0159-25）。
 *
 * <p>BOT 設定・送受信ログは従来から管理者専用（MEMBER は 403）。SNS フィード設定の一覧・プレビューは在籍者向けで、
 * 非公開チームでは正規メンバー以上に限る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W7 line の親チーム上限 回帰 IT（AC-0159-25）")
class LineScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    private static final String WEBHOOK_SECRET = "w7-webhook-secret-0001";

    @Autowired private PlatformTransactionManager tm;

    private Long feedId;
    private Long otherTeamFeedId;
    private Long roleOnlyAdminId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "line.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@feed" -> String.valueOf(feedId);
            case "@otherTeamFeed" -> String.valueOf(otherTeamFeedId);
            case "@absent" -> "999999999";
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        LineBotConfigEntity config = LineBotConfigEntity.builder().scopeType(ScopeType.TEAM).scopeId(fx.teamId)
                .channelId("w7-channel").channelSecretEnc(new byte[]{1, 2, 3}).channelAccessTokenEnc(new byte[]{4, 5, 6})
                .webhookSecret(WEBHOOK_SECRET).configuredBy(admin).build();
        em.persist(config);
        em.persist(LineMessageLogEntity.builder().lineBotConfigId(config.getId()).direction(MessageDirection.OUTBOUND)
                .messageType(LineMessageType.TEXT).contentSummary("上限試練のログ").build());
        feedId = persistFeed(fx.teamId, admin, "w7_team_feed");
        otherTeamFeedId = persistFeed(fx.otherTeamId, admin, "w7_other_team_feed");
        em.flush();
    }

    private Long persistFeed(Long teamId, Long admin, String username) {
        SnsFeedConfigEntity feed = SnsFeedConfigEntity.builder().scopeType(ScopeType.TEAM).scopeId(teamId)
                .provider(SnsProvider.INSTAGRAM).accountUsername(username).configuredBy(admin).build();
        em.persist(feed);
        return feed.getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            em.createQuery("DELETE FROM LineMessageLogEntity l WHERE l.lineBotConfigId IN "
                    + "(SELECT c.id FROM LineBotConfigEntity c WHERE c.scopeType = :type AND c.scopeId IN (:ids))")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM LineBotConfigEntity c WHERE c.scopeType = :type AND c.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM SnsFeedConfigEntity f WHERE f.scopeType = :type AND f.scopeId IN (:ids)")
                    .setParameter("type", ScopeType.TEAM).setParameter("ids", teams).executeUpdate();
            if (roleOnlyAdminId != null) {
                ScopeContentRoleOnlyAdmin.delete(em, roleOnlyAdminId);
            }
        });
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: Matrix 表に line の全読み取り経路が載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrder("R-line-1", "R-line-2", "R-line-3", "R-line-4");
    }

    @Test
    @DisplayName("AC-0159-25: 別チームのフィード ID を自チームの URL でプレビューしても、不在 ID と同一応答（IDOR にならない）")
    void 別チームのIDは不在IDと同一応答() throws Exception {
        String path = "/api/v1/teams/{teamId}/sns/feeds/{feedId}/preview";
        Response other = perform(new Route("R-line-x", "GET", path, Map.of("feedId", "@otherTeamFeed"), Map.of()),
                Actor.ADMIN);
        Response absent = perform(new Route("R-line-x", "GET", path, Map.of("feedId", "@absent"), Map.of()),
                Actor.ADMIN);
        assertThat(isRejection(other)).as("別チームの ID は拒否: %s", other).isTrue();
        assertThat(sameAsOutsider(other, absent)).as("別チームの ID は不在 ID と同一: other=%s absent=%s", other, absent)
                .isTrue();
        assertThat(other.body()).doesNotContain("w7_other_team_feed");
    }

    @Test
    @DisplayName("AC-0159-25: BOT 設定・送受信ログは在籍を失い ADMIN ロールだけ残った者を通さず、部外者と同一応答（ロール単独の高速パスにも上限を重ねる）")
    void 在籍なしロール残存の管理者はBOT設定とログを見られない() throws Exception {
        roleOnlyAdminId = new TransactionTemplate(tm).execute(t -> ScopeContentRoleOnlyAdmin.create(em, fixture));
        for (String suffix : List.of("line/config", "line/logs")) {
            String path = "/api/v1/teams/" + fixture.teamId + "/" + suffix;
            Response roleOnly = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, roleOnlyAdminId);
            Response outsider = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", suffix, outsider).isTrue();
            assertThat(sameAsOutsider(roleOnly, outsider)).as("%s 在籍なし・ロール残存は部外者と同一: %s / %s", suffix,
                    roleOnly, outsider).isTrue();
        }
    }

    @Test
    @DisplayName("AC-0159-25: BOT 設定の更新は在籍を失い ADMIN ロールだけ残った者を 403 で拒み、保存済みの Webhook URL を返さず、設定も書き換えない")
    void 在籍なしロール残存の管理者はBOT設定を更新できない() throws Exception {
        roleOnlyAdminId = new TransactionTemplate(tm).execute(t -> ScopeContentRoleOnlyAdmin.create(em, fixture));
        String path = "/api/v1/teams/" + fixture.teamId + "/line/config";
        String json = "{\"channelId\":\"x\"}";

        Response roleOnly = ScopeContentRoleOnlyAdmin.put(mvc, objectMapper, path, json, roleOnlyAdminId);
        assertThat(roleOnly.body()).as("保存済みの URL を返さない").doesNotContain(WEBHOOK_SECRET, "webhookUrl");
        assertThat(roleOnly.status()).isEqualTo(403);
        assertThat(roleOnly.code()).isEqualTo("COMMON_002");
        assertThat(savedChannelId()).as("設定を書き換えない").isEqualTo("w7-channel");

        // 対照: 在籍のある ADMIN は同じ本文で更新できる
        Response admin = ScopeContentRoleOnlyAdmin.put(mvc, objectMapper, path, json, fixture.user(Actor.ADMIN));
        assertThat(admin.status()).as("在籍のある ADMIN: %s", admin).isEqualTo(200);
        assertThat(admin.body()).contains(WEBHOOK_SECRET);
        assertThat(savedChannelId()).isEqualTo("x");
    }

    private Object savedChannelId() {
        return em.createNativeQuery("SELECT channel_id FROM line_bot_configs "
                        + "WHERE scope_type = 'TEAM' AND scope_id = :sid AND deleted_at IS NULL")
                .setParameter("sid", fixture.teamId)
                .getSingleResult();
    }
}
