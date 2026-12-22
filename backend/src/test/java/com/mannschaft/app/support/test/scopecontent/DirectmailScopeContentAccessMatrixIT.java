package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.directmail.entity.DirectMailLogEntity;
import com.mannschaft.app.directmail.entity.DirectMailRecipientEntity;
import com.mannschaft.app.directmail.entity.DirectMailTemplateEntity;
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
 * CMP-261124-0159 PR-W7: ダイレクトメール（チーム）の親チーム上限の回帰 IT（F00 §20.9 AC-0159-25）。
 *
 * <p>権限あり（ADMIN・DEPUTY_ADMIN・MEMBER）は本戦役前どおり、権限なし（在籍サポーター・ゲスト・部外者・他チーム・他組織）は
 * 部外者と同一応答（status・error.code・error.message の完全一致）。受信者一覧は従来から管理者専用（MEMBER は 403）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W7 directmail の親チーム上限 回帰 IT（AC-0159-25）")
class DirectmailScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager tm;

    private Long mailId;
    private Long otherTeamMailId;
    private Long roleOnlyAdminId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "directmail.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@mail" -> String.valueOf(mailId);
            case "@otherTeamMail" -> String.valueOf(otherTeamMailId);
            case "@absent" -> "999999999";
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        mailId = persistMail(fx.teamId, admin, "上限試練のメール件名");
        otherTeamMailId = persistMail(fx.otherTeamId, admin, "他チームのメール件名");
        em.persist(DirectMailRecipientEntity.builder().mailLogId(mailId).userId(admin).email("w7-recipient@example.com")
                .build());
        em.persist(DirectMailTemplateEntity.builder().scopeType("TEAM").scopeId(fx.teamId).name("上限試練のテンプレート")
                .subject("テンプレート件名").bodyMarkdown("本文").createdBy(admin).build());
        em.flush();
    }

    private Long persistMail(Long teamId, Long senderId, String subject) {
        DirectMailLogEntity mail = DirectMailLogEntity.builder().scopeType("TEAM").scopeId(teamId).senderId(senderId)
                .subject(subject).bodyMarkdown("本文").bodyHtml("<p>本文</p>").recipientType("ALL").build();
        em.persist(mail);
        return mail.getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
            em.createQuery("DELETE FROM DirectMailRecipientEntity r WHERE r.mailLogId IN "
                    + "(SELECT m.id FROM DirectMailLogEntity m WHERE m.scopeType = 'TEAM' AND m.scopeId IN (:ids))")
                    .setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM DirectMailLogEntity m WHERE m.scopeType = 'TEAM' AND m.scopeId IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
            em.createQuery("DELETE FROM DirectMailTemplateEntity t WHERE t.scopeType = 'TEAM' AND t.scopeId IN (:ids)")
                    .setParameter("ids", teams).executeUpdate();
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
    @DisplayName("AC-0159-25: Matrix 表に directmail の全読み取り経路が載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrder("R-directmail-1", "R-directmail-2", "R-directmail-3", "R-directmail-4",
                        "R-directmail-5");
    }

    @Test
    @DisplayName("AC-0159-25: 別チームのメール ID を自チームの URL で引いても、不在 ID と同一応答（IDOR にならない）")
    void 別チームのIDは不在IDと同一応答() throws Exception {
        for (String path : List.of("/api/v1/teams/{teamId}/direct-mails/{mailId}",
                "/api/v1/teams/{teamId}/direct-mails/{mailId}/stats")) {
            Response other = perform(new Route("R-directmail-x", "GET", path, Map.of("mailId", "@otherTeamMail"),
                    Map.of()), Actor.ADMIN);
            Response absent = perform(new Route("R-directmail-x", "GET", path, Map.of("mailId", "@absent"),
                    Map.of()), Actor.ADMIN);
            assertThat(isRejection(other)).as("%s 別チームの ID は拒否: %s", path, other).isTrue();
            assertThat(sameAsOutsider(other, absent)).as("%s 別チームの ID は不在 ID と同一: other=%s absent=%s",
                    path, other, absent).isTrue();
            assertThat(other.body()).doesNotContain("他チームのメール件名");
        }
    }

    @Test
    @DisplayName("AC-0159-25: 受信者一覧は在籍を失い ADMIN ロールだけ残った者を通さず、部外者と同一応答（ロール単独の高速パスにも上限を重ねる）")
    void 在籍なしロール残存の管理者は受信者一覧を見られない() throws Exception {
        roleOnlyAdminId = new TransactionTemplate(tm).execute(t -> ScopeContentRoleOnlyAdmin.create(em, fixture));
        String path = "/api/v1/teams/" + fixture.teamId + "/direct-mails/" + mailId + "/recipients";
        Response roleOnly = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, roleOnlyAdminId);
        Response outsider = ScopeContentRoleOnlyAdmin.get(mvc, objectMapper, path, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        assertThat(sameAsOutsider(roleOnly, outsider)).as("在籍なし・ロール残存は部外者と同一: %s / %s", roleOnly, outsider)
                .isTrue();
        assertThat(roleOnly.body()).doesNotContain("w7-recipient@example.com");
    }

    @Test
    @DisplayName("AC-0159-25: メールプレビュー（読み取り用 POST）は権限あり 2xx、権限なしは部外者と同一応答")
    void 読み取り用POSTのプレビューは権限なしに部外者と同一応答() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/direct-mails/preview";
        String json = "{\"bodyMarkdown\":\"# 見出し\"}";
        Response outsider = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response r = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(actor));
            assertThat(r.status()).as("権限あり %s: %s", actor, r).isBetween(200, 299);
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response r = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(actor));
            assertThat(sameAsOutsider(r, outsider)).as("権限なし %s は部外者と同一応答: %s / %s", actor, r, outsider).isTrue();
        }
    }

    @Test
    @DisplayName("AC-0159-25: 配信対象数見積（読み取り用 POST）は ADMIN・DEPUTY_ADMIN が 2xx、MEMBER は従来どおり 403、権限なしは部外者と同一応答")
    void 読み取り用POSTの宛先見積は管理者専用のまま権限なしに部外者と同一応答() throws Exception {
        String path = "/api/v1/teams/" + fixture.teamId + "/direct-mails/estimate-recipients";
        String json = "{\"recipientType\":\"ALL\"}";
        Response outsider = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(Actor.OUTSIDER));
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response r = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(actor));
            if (actor == Actor.MEMBER) {
                assertThat(r.status()).as("MEMBER は従来どおり 403: %s", r).isEqualTo(403);
            } else {
                assertThat(r.status()).as("権限あり %s: %s", actor, r).isBetween(200, 299);
            }
        }
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response r = ScopeContentRoleOnlyAdmin.post(mvc, objectMapper, path, json, fixture.user(actor));
            assertThat(sameAsOutsider(r, outsider)).as("権限なし %s は部外者と同一応答: %s / %s", actor, r, outsider).isTrue();
        }
    }
}
