package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261207-0834 掲載の取り下げ（試練）。軍議 AC の F（AC-38〜43・77 の紐付け解除・78）。
 *
 * <p>API 契約: {@code DELETE /api/v1/blog/publications/{postId}}（postId は写しの記事 ID）→ 204。
 * 予約公開バッチをまたぐ AC-42 の後半は {@code BlogPublicationScheduleIT}、容量の戻りを含む AC-77 は
 * {@code BlogPublicationMediaIT}。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載の取り下げ（試練）")
class BlogPublicationWithdrawIT extends BlogPublicationItSupport {

    @Override
    protected boolean requiresCommittedSoccerTeam() {
        return true;
    }


    private String slugOf(long postId) {
        return String.valueOf(postRow(postId).get("slug"));
    }

    @Test
    @DisplayName("AC-38: 部長が写しを取り下げると 204。写しは論理削除、申請は WITHDRAWN・reviewer=部長・reviewed_at 入り、写しの URL は 404、旧版の APPROVED 行は不変")
    void ac38_部長の取り下げ() throws Exception {
        long postId = personalPost(c.yamada);
        Copy old = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
        // 旧版: 写しはすでに新しい申請を指している（old.requestId は写しから外れた旧版の APPROVED 行）
        UUID current = requestInStatus(postId, c.yamada, c.soccer, null,
                com.mannschaft.app.cms.PublicationRequestStatus.APPROVED);
        inTx(() -> {
            em.createNativeQuery("UPDATE blog_posts SET publication_request_id = :r WHERE id = :id")
                    .setParameter("r", bin(current)).setParameter("id", old.copyId()).executeUpdate();
            em.flush();
            em.clear();
        });
        Map<String, Object> oldBefore = requestRow(old.requestId());
        String slug = slugOf(old.copyId());

        assertThat(outcome(withdraw(c.bucho, old.copyId()))).isEqualTo("204");

        assertThat(postRow(old.copyId()).get("deleted_at")).isNotNull();
        Map<String, Object> r = requestRow(current);
        assertThat(r.get("status")).isEqualTo("WITHDRAWN");
        assertThat(((Number) r.get("reviewer_id")).longValue()).isEqualTo(c.bucho);
        assertThat(r.get("reviewed_at")).isNotNull();
        assertThat(requestRow(old.requestId())).isEqualTo(oldBefore);
        assertThat(outcome(send(get("/api/v1/blog/posts/{slug}", slug).param("teamId", c.soccer.toString()),
                c.sato, null))).startsWith("404");
    }

    @Test
    @DisplayName("AC-39: 作者の山田さんも取り下げられ reviewer=山田。サッカー部を脱退した後でも取り下げられる")
    void ac39_作者の取り下げ() throws Exception {
        long postId = personalPost(c.yamada);
        Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
        assertThat(outcome(withdraw(c.yamada, copy.copyId()))).isEqualTo("204");
        assertThat(((Number) requestRow(copy.requestId()).get("reviewer_id")).longValue()).isEqualTo(c.yamada);

        long other = personalPost(c.yamada);
        Copy afterLeave = publishedTeamCopy(other, Visibility.MEMBERS_ONLY);
        leaveTeam(c.yamada, c.soccer);
        assertThat(outcome(withdraw(c.yamada, afterLeave.copyId()))).isEqualTo("204");
        assertThat(requestStatus(afterLeave.requestId())).isEqualTo("WITHDRAWN");
    }

    @Test
    @DisplayName("AC-40: 副部長B・佐藤さんは閲覧できる写しなら 403 COMMON_002・閲覧できない写しなら 404 CMS_001。部外者・運営は 404 CMS_001（PUBLIC の写しなら 403）")
    void ac40_書込できない者() throws Exception {
        Copy members = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
        Copy admins = publishedTeamCopy(personalPost(c.yamada), Visibility.ADMINS_AND_ABOVE);
        Copy open = publishedTeamCopy(personalPost(c.yamada), Visibility.PUBLIC);
        for (Long viewer : List.of(c.deputyB, c.sato)) {
            assertThat(outcome(withdraw(viewer, members.copyId()))).as("viewer=%d 可視", viewer)
                    .isEqualTo("403 COMMON_002");
            assertThat(outcome(withdraw(viewer, admins.copyId()))).as("viewer=%d 不可視", viewer)
                    .isEqualTo("404 CMS_001");
        }
        for (Long viewer : List.of(c.outsider, c.sysAdmin)) {
            assertThat(outcome(withdraw(viewer, members.copyId()))).as("viewer=%d", viewer).isEqualTo("404 CMS_001");
            assertThat(outcome(withdraw(viewer, open.copyId()))).as("viewer=%d PUBLIC", viewer)
                    .isEqualTo("403 COMMON_002");
        }
        assertThat(requestStatus(members.requestId())).isEqualTo("APPROVED");
        assertThat(postRow(members.copyId()).get("deleted_at")).isNull();
    }

    @Test
    @DisplayName("AC-41: 写しでない postId（直接記事・個人記事・不存在・取り下げ済みの写し）は部長でも 404 CMS_001。再度の取り下げで申請の状態は変わらない")
    void ac41_写しでない() throws Exception {
        long direct = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                LocalDateTime.now().minusDays(1));
        long personal = personalPost(c.yamada);
        for (long id : new long[]{direct, personal, MISSING_ID}) {
            assertThat(outcome(withdraw(c.bucho, id))).as("postId=%d", id).isEqualTo("404 CMS_001");
        }
        Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
        assertThat(outcome(withdraw(c.bucho, copy.copyId()))).isEqualTo("204");
        Map<String, Object> after = requestRow(copy.requestId());
        assertThat(outcome(withdraw(c.bucho, copy.copyId()))).isEqualTo("404 CMS_001");
        assertThat(requestRow(copy.requestId())).isEqualTo(after);
    }

    @Test
    @DisplayName("AC-42: 予約中（DRAFT＋未来）の写しを取り下げると論理削除される。山田さんが脱退した後でも取り下げられる")
    void ac42_予約中の取り下げ() throws Exception {
        long postId = personalPost(c.yamada);
        Copy reserved = copyOf(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY, PostStatus.DRAFT,
                LocalDateTime.now().plusDays(1));
        leaveTeam(c.yamada, c.soccer);
        assertThat(outcome(withdraw(c.yamada, reserved.copyId()))).isEqualTo("204");
        assertThat(postRow(reserved.copyId()).get("deleted_at")).isNotNull();
        assertThat(requestStatus(reserved.requestId())).isEqualTo("WITHDRAWN");
    }

    @Test
    @DisplayName("AC-43: 取り下げた後に再申請して承認されると、新しい行の写しができる")
    void ac43_取り下げ後の再掲載() throws Exception {
        long postId = personalPost(c.yamada);
        Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
        assertThat(outcome(withdraw(c.bucho, copy.copyId()))).isEqualTo("204");
        UUID again = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
        assertThat(outcome(approve(c.bucho, again, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
        Map<String, Object> fresh = liveTeamCopy(postId, c.soccer);
        assertThat(fresh).isNotNull();
        assertThat(((Number) fresh.get("id")).longValue()).isNotEqualTo(copy.copyId());
    }

    @Test
    @DisplayName("AC-77: 手動の取り下げで、写しに紐づく複製画像の紐付けが外れる（blog_post_id が NULL になり孤立掃除の対象に戻る）")
    void ac77_画像の紐付け解除() throws Exception {
        long postId = personalPost(c.yamada);
        Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
        Long mediaId = inTx(() -> {
            BlogMediaUploadEntity media = BlogMediaUploadEntity.builder().uploaderId(c.yamada)
                    .blogPostId(copy.copyId()).scopeType("TEAM").scopeId(c.soccer)
                    .s3Key("blog/TEAM/" + c.soccer + "/wd-" + c.key + ".png").fileSize(1024L)
                    .contentType("image/png").build();
            em.persist(media);
            em.flush();
            return media.getId();
        });
        assertThat(outcome(withdraw(c.bucho, copy.copyId()))).isEqualTo("204");
        assertThat(jdbc.queryForObject("SELECT blog_post_id FROM blog_media_uploads WHERE id = ?", Long.class,
                mediaId)).isNull();
    }

    @Test
    @DisplayName("AC-78: 写しを元にしたお知らせ（BLOG_POST）は、写しの取り下げ後に一覧から出なくなる")
    void ac78_お知らせの回帰() throws Exception {
        Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.MEMBERS_ONLY);
        assertThat(outcome(send(post("/api/v1/teams/{teamId}/announcements", c.soccer), c.bucho,
                Map.of("sourceType", "BLOG_POST", "sourceId", copy.copyId())))).isEqualTo("201");
        assertThat(announcementListed(copy.copyId())).isTrue();

        assertThat(outcome(withdraw(c.bucho, copy.copyId()))).isEqualTo("204");
        flush();
        assertThat(announcementListed(copy.copyId())).isFalse();
    }

    private boolean announcementListed(long copyId) throws Exception {
        var result = send(get("/api/v1/teams/{teamId}/announcements", c.soccer), c.sato, null);
        assertThat(outcome(result)).isEqualTo("200");
        return result.getResponse().getContentAsString().contains("\"sourceId\":" + copyId);
    }
}
