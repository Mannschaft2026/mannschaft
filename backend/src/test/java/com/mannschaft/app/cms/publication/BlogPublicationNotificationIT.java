package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.Visibility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261207-0834 掲載申請の通知（試練）。AC-15c・17・18・33・35c・68・69。
 *
 * <p>通知は commit 後に非同期で送る（AFTER_COMMIT）ため、このクラスはテストのトランザクションを持たず、
 * notifications 表を待ってから数える。通知の種類（notification_type）は
 * {@code BLOG_PUBLICATION_REQUESTED}・{@code BLOG_PUBLICATION_AUTO_PUBLISHED}・{@code BLOG_PUBLICATION_APPROVED}・
 * {@code BLOG_PUBLICATION_REJECTED} を契約とする。</p>
 *
 * <p>DEPUTY_ADMIN の MANAGE_CONTENT の既定付与は、副部長B を「権限なし」にするため各テストの間だけ外し、終わったら戻す
 * （トランザクションを持たないため。テストは 1 本ずつ走る）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載申請の通知（試練）")
class BlogPublicationNotificationIT extends BlogPublicationItSupport {

    private static final String DEFAULT_GRANT_SQL = "UPDATE role_permissions rp JOIN roles r ON r.id = rp.role_id "
            + "JOIN permissions p ON p.id = rp.permission_id SET rp.is_default = ? "
            + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = ?";

    private Boolean originalDefault;

    @BeforeEach
    void revokeDeputyDefault() {
        originalDefault = jdbc.queryForObject("SELECT MAX(rp.is_default) FROM role_permissions rp "
                + "JOIN roles r ON r.id = rp.role_id JOIN permissions p ON p.id = rp.permission_id "
                + "WHERE r.name = 'DEPUTY_ADMIN' AND p.name = ?", Boolean.class, MANAGE_CONTENT);
        jdbc.update(DEFAULT_GRANT_SQL, false, MANAGE_CONTENT);
    }

    @AfterEach
    void restoreDeputyDefault() {
        if (originalDefault != null) {
            jdbc.update(DEFAULT_GRANT_SQL, originalDefault, MANAGE_CONTENT);
        }
    }

    /** 期待の件数になるまで待ち、少し置いてから全員の件数を返す（届かないことも確かめるため）。 */
    private Map<Long, Long> countsAfter(String type, Map<Long, Long> expected, List<Long> others)
            throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline
                && expected.entrySet().stream().anyMatch(e -> notificationCount(e.getKey(), type) < e.getValue())) {
            Thread.sleep(100);
        }
        Thread.sleep(500);
        Map<Long, Long> got = new java.util.LinkedHashMap<>();
        for (Long user : expected.keySet()) {
            got.put(user, notificationCount(user, type));
        }
        for (Long user : others) {
            got.put(user, notificationCount(user, type));
        }
        return got;
    }

    @Test
    @DisplayName("AC-18: 承認不要 OFF の申請（201）で部長と副部長A に申請通知が 1 件ずつ届き、副部長B・佐藤さん・運営には届かない")
    void ac18_申請通知() throws Exception {
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
        Map<Long, Long> got = countsAfter(NOTIF_REQUESTED, Map.of(c.bucho, 1L, c.deputyA, 1L),
                List.of(c.deputyB, c.sato, c.sysAdmin, c.yamada));
        assertThat(got).containsEntry(c.bucho, 1L).containsEntry(c.deputyA, 1L)
                .containsEntry(c.deputyB, 0L).containsEntry(c.sato, 0L).containsEntry(c.sysAdmin, 0L);
    }

    @Test
    @DisplayName("AC-18: 申請が 4xx になったときは通知を送らない")
    void ac18_失敗した申請は通知しない() throws Exception {
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toTeam(c.baseball, "MEMBERS_ONLY")))).startsWith("4");
        Map<Long, Long> got = countsAfter(NOTIF_REQUESTED, Map.of(), List.of(c.outsider));
        assertThat(got).containsEntry(c.outsider, 0L);
    }

    @Test
    @DisplayName("AC-15c: 部長自身の申請では副部長A にだけ 1 件届き、部長本人には届かない。部長の自己承認で部長本人への承認通知は送らない")
    void ac15c_操作者は宛先から除く() throws Exception {
        long postId = personalPost(c.bucho);
        MvcHolder holder = new MvcHolder();
        holder.result = apply(c.bucho, postId, toTeam(c.soccer, "MEMBERS_ONLY"));
        assertThat(outcome(holder.result)).isEqualTo("201");
        Map<Long, Long> requested = countsAfter(NOTIF_REQUESTED, Map.of(c.deputyA, 1L), List.of(c.bucho));
        assertThat(requested).containsEntry(c.deputyA, 1L).containsEntry(c.bucho, 0L);

        UUID id = requestIdOf(holder.result);
        assertThat(outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        Map<Long, Long> approved = countsAfter(NOTIF_APPROVED, Map.of(), List.of(c.bucho));
        assertThat(approved).containsEntry(c.bucho, 0L);
    }

    private static final class MvcHolder {
        org.springframework.test.web.servlet.MvcResult result;
    }

    @Test
    @DisplayName("AC-17: 承認不要 ON の即掲載で、部長と副部長A に「掲載されました」が 1 件ずつ届き、副部長B・佐藤さん・鈴木さん・運営には届かない")
    void ac17_即掲載の通知() throws Exception {
        setAutoApprove(c.soccer, null, true);
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
        Map<Long, Long> got = countsAfter(NOTIF_AUTO_PUBLISHED, Map.of(c.bucho, 1L, c.deputyA, 1L),
                List.of(c.deputyB, c.sato, c.suzuki, c.sysAdmin));
        assertThat(got).containsEntry(c.bucho, 1L).containsEntry(c.deputyA, 1L).containsEntry(c.deputyB, 0L)
                .containsEntry(c.sato, 0L).containsEntry(c.suzuki, 0L).containsEntry(c.sysAdmin, 0L);
    }

    @Test
    @DisplayName("AC-33: 承認で山田さんに承認通知が 1 件届く（commit 後）")
    void ac33_承認通知() throws Exception {
        UUID id = pendingRequest(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        assertThat(outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        assertThat(countsAfter(NOTIF_APPROVED, Map.of(c.yamada, 1L), List.of()))
                .containsEntry(c.yamada, 1L);
    }

    @Test
    @DisplayName("AC-35c: 却下で山田さんに理由つきの却下通知が 1 件届く。却下が 4xx（version 不一致）なら 0 件")
    void ac35c_却下通知() throws Exception {
        UUID id = pendingRequest(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        assertThat(outcome(reject(c.bucho, id, rejectBody(9, "古い版")))).isEqualTo("409 CMS_009");
        assertThat(countsAfter(NOTIF_REJECTED, Map.of(), List.of(c.yamada))).containsEntry(c.yamada, 0L);

        assertThat(outcome(reject(c.bucho, id, rejectBody(1, "写真の許可が無い")))).isEqualTo("200");
        assertThat(countsAfter(NOTIF_REJECTED, Map.of(c.yamada, 1L), List.of())).containsEntry(c.yamada, 1L);
        String body = jdbc.queryForObject("SELECT CONCAT_WS(' ', title, body) FROM notifications "
                + "WHERE user_id = ? AND notification_type = ?", String.class, c.yamada, NOTIF_REJECTED);
        assertThat(body).contains("写真の許可が無い");
    }

    @Test
    @DisplayName("AC-68: フットサル部（DEPUTY 0 人）への申請では監督にだけ 1 件届き、例外にならない")
    void ac68_副管理者のいないチーム() throws Exception {
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toTeam(c.futsal, "MEMBERS_ONLY")))).isEqualTo("201");
        assertThat(countsAfter(NOTIF_REQUESTED, Map.of(c.kantoku, 1L), List.of(c.bucho)))
                .containsEntry(c.kantoku, 1L).containsEntry(c.bucho, 0L);
    }

    @Test
    @DisplayName("AC-69: 協会宛ての申請では会長と副会長A に 1 件ずつ届き、副会長B・サッカー部の部長・副部長A には届かない")
    void ac69_組織宛て() throws Exception {
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toOrg(c.association, "MEMBERS_ONLY")))).isEqualTo("201");
        Map<Long, Long> got = countsAfter(NOTIF_REQUESTED, Map.of(c.kaicho, 1L, c.fukuA, 1L),
                List.of(c.fukuB, c.bucho, c.deputyA));
        assertThat(got).containsEntry(c.kaicho, 1L).containsEntry(c.fukuA, 1L).containsEntry(c.fukuB, 0L)
                .containsEntry(c.bucho, 0L).containsEntry(c.deputyA, 0L);
    }
}
