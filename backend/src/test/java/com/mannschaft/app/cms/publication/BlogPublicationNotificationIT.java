package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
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
 * <p><b>副部長B・副会長B（MANAGE_CONTENT なし）を宛先から外すことは、このクラスでは確かめない。</b>
 * DEPUTY_ADMIN の MANAGE_CONTENT は既定付与（{@code role_permissions.is_default=1}）で、権限なしの副管理者は既定を
 * 外さないと作れない。このクラスは commit 後の非同期配送を待つためテストのトランザクションを持てず、既定を外すと
 * 共有の DB を書き換えて並行に走る他のテストへ波及する。宛先の絞り込み（ADMIN ＋権限つき DEPUTY_ADMIN だけ）は、
 * 既定をトランザクションの中だけで外せる {@link BlogPublicationNotificationRecipientIT} で確かめる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載申請の通知（試練）")
class BlogPublicationNotificationIT extends BlogPublicationItSupport {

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
    @DisplayName("AC-18: 承認不要 OFF の申請（201）で部長と副部長A に申請通知が 1 件ずつ届き、佐藤さん・運営・申請者には届かない（副部長B は宛先の IT で確かめる）")
    void ac18_申請通知() throws Exception {
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
        Map<Long, Long> got = countsAfter(NOTIF_REQUESTED, Map.of(c.bucho, 1L, c.deputyA, 1L),
                List.of(c.sato, c.sysAdmin, c.yamada));
        assertThat(got).containsEntry(c.bucho, 1L).containsEntry(c.deputyA, 1L)
                .containsEntry(c.sato, 0L).containsEntry(c.sysAdmin, 0L).containsEntry(c.yamada, 0L);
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
    @DisplayName("AC-17: 承認不要 ON の即掲載で、部長と副部長A に「掲載されました」が 1 件ずつ届き、佐藤さん・鈴木さん・運営には届かない（副部長B は宛先の IT で確かめる）")
    void ac17_即掲載の通知() throws Exception {
        setAutoApprove(c.soccer, null, true);
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
        Map<Long, Long> got = countsAfter(NOTIF_AUTO_PUBLISHED, Map.of(c.bucho, 1L, c.deputyA, 1L),
                List.of(c.sato, c.suzuki, c.sysAdmin));
        assertThat(got).containsEntry(c.bucho, 1L).containsEntry(c.deputyA, 1L)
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

    private String approvedBody(long userId) {
        return jdbc.queryForObject("SELECT body FROM notifications WHERE user_id = ? AND notification_type = ? "
                + "ORDER BY id DESC LIMIT 1", String.class, userId, NOTIF_APPROVED);
    }

    @Test
    @DisplayName("AC-33a: 予約日時つきの承認では、承認通知は「掲載されました」と断定せず、掲載の予定日時を伝える。即時の承認では「掲載されました」と伝える（検分 P2）")
    void ac33a_予約承認の通知文言() throws Exception {
        UUID now = pendingRequest(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        assertThat(outcome(approve(c.bucho, now, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        assertThat(countsAfter(NOTIF_APPROVED, Map.of(c.yamada, 1L), List.of())).containsEntry(c.yamada, 1L);
        assertThat(approvedBody(c.yamada)).contains("掲載されました").doesNotContain("予定");

        OffsetDateTime at = OffsetDateTime.now(ZoneOffset.UTC).plusDays(3).truncatedTo(ChronoUnit.MINUTES);
        UUID scheduled = pendingRequest(personalPost(c.yamada), c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        Map<String, Object> body = approveBody(1, "MEMBERS_ONLY");
        body.put("scheduledAt", at.toString());
        assertThat(outcome(approve(c.bucho, scheduled, body))).isEqualTo("200");
        assertThat(countsAfter(NOTIF_APPROVED, Map.of(c.yamada, 2L), List.of())).containsEntry(c.yamada, 2L);
        String wall = at.atZoneSameInstant(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime()
                .format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm"));
        assertThat(approvedBody(c.yamada)).doesNotContain("掲載されました").contains("予定").contains(wall);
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
    @DisplayName("AC-69: 協会宛ての申請では会長と副会長A に 1 件ずつ届き、サッカー部の部長・副部長A には届かない（副会長B は宛先の IT で確かめる）")
    void ac69_組織宛て() throws Exception {
        long postId = personalPost(c.yamada);
        assertThat(outcome(apply(c.yamada, postId, toOrg(c.association, "MEMBERS_ONLY")))).isEqualTo("201");
        Map<Long, Long> got = countsAfter(NOTIF_REQUESTED, Map.of(c.kaicho, 1L, c.fukuA, 1L),
                List.of(c.bucho, c.deputyA));
        assertThat(got).containsEntry(c.kaicho, 1L).containsEntry(c.fukuA, 1L)
                .containsEntry(c.bucho, 0L).containsEntry(c.deputyA, 0L);
    }
}
