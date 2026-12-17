package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261207-0834 写しの閲覧の差分テスト（試練）。AC-23b・23c・23d・28b・59。
 *
 * <p>写しは承認 API で作る（写しの行を直接作らない）。同じ visibility・状態のサッカー部の直接記事を対照に置き、
 * 閲覧者ごとの応答が一致することを確かめる。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 写しの閲覧の差分（試練）")
class BlogPublicationVisibilityDiffIT extends BlogPublicationItSupport {

    private static final String POSTS = "/api/v1/blog/posts";

    /** 承認 API で写しを作り、写しの記事 ID を返す。 */
    private long approvedCopy(String visibility, String scheduledAt) throws Exception {
        long postId = personalPost(c.yamada);
        UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.valueOf(visibility));
        Map<String, Object> body = approveBody(1, visibility);
        if (scheduledAt != null) {
            body.put("scheduledAt", scheduledAt);
        }
        assertThat(outcome(approve(c.bucho, id, body))).isEqualTo("200");
        return ((Number) liveTeamCopy(postId, c.soccer).get("id")).longValue();
    }

    private String detail(Long viewer, long postId) throws Exception {
        return outcome(send(get(POSTS + "/{slug}", postRow(postId).get("slug")).param("teamId", c.soccer.toString()),
                viewer, null));
    }

    private String publicDetail(long postId) throws Exception {
        return outcome(send(get("/api/v1/public/teams/{teamId}/posts/{postId}", c.soccer, postId), null, null));
    }

    private boolean listed(Long viewer, long postId) throws Exception {
        MvcResult result = send(get(POSTS).param("teamId", c.soccer.toString()).param("size", "100"), viewer, null);
        assertThat(outcome(result)).isEqualTo("200");
        for (var item : data(result)) {
            if (item.path("id").asLong() == postId) {
                return true;
            }
        }
        return false;
    }

    private List<Long> everyone() {
        return Arrays.asList(c.yamada, c.bucho, c.deputyA, c.deputyB, c.sato, c.suzuki, c.outsider, null);
    }

    @Test
    @DisplayName("AC-23b: 通常の詳細 API で、MEMBERS_ONLY の写しは同じ状態の直接記事と同じ結果（佐藤さん 200・部外者 404・未認証 401）")
    void ac23b_詳細の差分() throws Exception {
        long copy = approvedCopy("MEMBERS_ONLY", null);
        long direct = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                LocalDateTime.now().minusDays(1));
        for (Long viewer : everyone()) {
            assertThat(detail(viewer, copy)).as("viewer=%s", viewer).isEqualTo(detail(viewer, direct));
        }
        assertThat(detail(c.sato, copy)).isEqualTo("200");
        assertThat(detail(c.outsider, copy)).startsWith("404");
        assertThat(detail(null, copy)).startsWith("401");
    }

    @Test
    @DisplayName("AC-23c: 未認証の公開詳細 API で、PUBLIC の写しは PUBLIC・public_visible=true の直接記事と同じ結果、MEMBERS_ONLY の写しは出ない")
    void ac23c_公開詳細の差分() throws Exception {
        long open = approvedCopy("PUBLIC", null);
        long closed = approvedCopy("MEMBERS_ONLY", null);
        long direct = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.PUBLIC,
                LocalDateTime.now().minusDays(1));
        assertThat(publicDetail(open)).isEqualTo(publicDetail(direct)).isEqualTo("200");
        assertThat(publicDetail(closed)).startsWith("404");
    }

    @Test
    @DisplayName("AC-23d: 写しはチームのブログ一覧に、承認で公開された後にだけ出る（PENDING・却下・取消・取り下げ済み・予約中では佐藤さんの一覧に出ない）")
    void ac23d_一覧() throws Exception {
        long postId = personalPost(c.yamada);
        for (PublicationRequestStatus s : List.of(PublicationRequestStatus.PENDING, PublicationRequestStatus.REJECTED,
                PublicationRequestStatus.CANCELLED)) {
            requestInStatus(personalPost(c.yamada), c.yamada, c.soccer, null, s);
        }
        long reserved = approvedCopy("MEMBERS_ONLY",
                OffsetDateTime.now(ZoneOffset.UTC).plusDays(2).truncatedTo(ChronoUnit.SECONDS).toString());
        long withdrawn = approvedCopy("MEMBERS_ONLY", null);
        assertThat(outcome(withdraw(c.bucho, withdrawn))).isEqualTo("204");
        assertThat(listed(c.sato, reserved)).as("予約中").isFalse();
        assertThat(listed(c.sato, withdrawn)).as("取り下げ済み").isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_posts WHERE source_post_id = ? AND deleted_at IS NULL",
                Long.class, postId)).isZero();

        long published = approvedCopy("MEMBERS_ONLY", null);
        assertThat(listed(c.sato, published)).as("承認で公開").isTrue();
    }

    @Test
    @DisplayName("AC-28b: 予約中の写しは佐藤さん・副部長B・鈴木さん・部外者・未認証の一覧・詳細・公開ページのどれにも出ず、作者・部長・副部長A は同じ状態の直接記事と同じ結果")
    void ac28b_予約中の可視性() throws Exception {
        String future = OffsetDateTime.now(ZoneOffset.UTC).plusDays(2).truncatedTo(ChronoUnit.SECONDS).toString();
        long copy = approvedCopy("PUBLIC", future);
        long direct = scopePost(c.soccer, null, c.yamada, PostStatus.DRAFT, Visibility.PUBLIC,
                LocalDateTime.now().plusDays(2));
        for (Long viewer : Arrays.asList(c.sato, c.deputyB, c.suzuki, c.outsider, null)) {
            assertThat(detail(viewer, copy)).as("viewer=%s 詳細", viewer).doesNotStartWith("200");
            if (viewer != null) {
                assertThat(listed(viewer, copy)).as("viewer=%s 一覧", viewer).isFalse();
            }
        }
        assertThat(publicDetail(copy)).startsWith("404");
        for (Long viewer : List.of(c.yamada, c.bucho, c.deputyA)) {
            assertThat(detail(viewer, copy)).as("viewer=%d 詳細の差分", viewer).isEqualTo(detail(viewer, direct));
            assertThat(listed(viewer, copy)).as("viewer=%d 一覧の差分", viewer).isEqualTo(listed(viewer, direct));
        }
    }

    @Test
    @DisplayName("AC-59: 作者がサッカー部を脱退しても、写しは残って部員に見え続ける")
    void ac59_脱退後も見える() throws Exception {
        long copy = approvedCopy("MEMBERS_ONLY", null);
        leaveTeam(c.yamada, c.soccer);
        assertThat(postRow(copy).get("deleted_at")).isNull();
        assertThat(detail(c.sato, copy)).isEqualTo("200");
        assertThat(listed(c.sato, copy)).isTrue();
    }
}
