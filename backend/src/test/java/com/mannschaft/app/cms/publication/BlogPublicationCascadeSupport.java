package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 掲載元の削除による連動の取り下げ（AC-56g）の舞台と検証。
 *
 * <p>山田さんの個人記事に、サッカー部と協会の写し・フットサル部宛ての PENDING（固定行つき）・
 * 写しから外れた旧版の APPROVED 行を置く。</p>
 */
abstract class BlogPublicationCascadeSupport extends BlogPublicationItSupport {

    /** 連動の舞台。 */
    protected record Stage(long postId, Copy soccerCopy, Copy assocCopy, UUID pending, UUID oldApproved,
                           Map<String, Object> oldApprovedRow) {
    }

    protected Stage stage(PostStatus sourceStatus) {
        long postId = personalPost(c.yamada, sourceStatus, Visibility.PUBLIC, LocalDateTime.now().minusDays(1));
        UUID oldApproved = requestInStatus(postId, c.yamada, c.soccer, null, PublicationRequestStatus.APPROVED);
        Copy soccer = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
        Copy assoc = copyOf(postId, c.yamada, null, c.association, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED,
                LocalDateTime.now().minusHours(1));
        UUID pending = pendingRequest(postId, c.yamada, c.futsal, null, Visibility.MEMBERS_ONLY);
        inTx(() -> {
            em.persist(BlogPostPublicationRequestMediaEntity.builder().publicationRequestId(pending)
                    .s3Key("blog/PERSONAL/" + c.yamada + "/cascade-" + UUID.randomUUID() + ".png").build());
            em.flush();
        });
        flush();
        return new Stage(postId, soccer, assoc, pending, oldApproved, requestRow(oldApproved));
    }

    /** AC-56g: 全掲載先の写しが論理削除・写しの申請は WITHDRAWN・PENDING は CANCELLED・固定行は消え・旧版は不変。 */
    protected void assertCascaded(Stage s) {
        flush();
        assertThat(postRow(s.postId()).get("deleted_at")).as("掲載元").isNotNull();
        assertThat(liveCopies(s.postId())).as("生存中の写し").isEmpty();
        assertThat(requestStatus(s.soccerCopy().requestId())).isEqualTo("WITHDRAWN");
        assertThat(requestStatus(s.assocCopy().requestId())).isEqualTo("WITHDRAWN");
        assertThat(requestStatus(s.pending())).isEqualTo("CANCELLED");
        assertThat(pinCount(s.pending())).isZero();
        assertThat(requestRow(s.oldApproved())).as("旧版の APPROVED 行").isEqualTo(s.oldApprovedRow());
    }

    /** 連動が起きていない（削除前のまま）。 */
    protected void assertUntouched(Stage s) {
        flush();
        assertThat(postRow(s.postId()).get("deleted_at")).isNull();
        assertThat(liveCopies(s.postId())).hasSize(2);
        assertThat(requestStatus(s.soccerCopy().requestId())).isEqualTo("APPROVED");
        assertThat(requestStatus(s.pending())).isEqualTo("PENDING");
        assertThat(pinCount(s.pending())).isEqualTo(1);
    }
}
