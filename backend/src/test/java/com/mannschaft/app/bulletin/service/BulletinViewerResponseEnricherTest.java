package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.AttachmentResponse;
import com.mannschaft.app.bulletin.dto.ReactionResponse;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/** 名無しさん第1弾（CMP-261222-2300）: ID だけを返す添付・リアクションの匿名化。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BulletinViewerResponseEnricher")
class BulletinViewerResponseEnricherTest {

    private static final long THREAD_ID = 100L;
    private static final long TEAM_ID = 1L;
    private static final long AUTHOR_ID = 10L;
    private static final long VIEWER_ID = 20L;

    @Mock private BulletinThreadRepository threadRepository;
    @Mock private BulletinReplyRepository replyRepository;
    @Mock private BulletinAuthorViews authorViews;
    @Mock private BulletinAccessGuard accessGuard;
    @InjectMocks private BulletinViewerResponseEnricher enricher;

    private void givenAnonymousAuthor() {
        given(threadRepository.findById(THREAD_ID)).willReturn(Optional.of(BulletinThreadEntity.builder()
                .id(THREAD_ID).scopeType(ScopeType.TEAM).scopeId(TEAM_ID).authorId(AUTHOR_ID).build()));
        given(authorViews.anonymousUserIds(eq(ScopeType.TEAM), eq(TEAM_ID), any()))
                .willReturn(Set.of(AUTHOR_ID));
    }

    @Test
    @DisplayName("名無しの作成者の添付は createdBy が null")
    void 名無しの添付はcreatedByがnull() {
        givenAnonymousAuthor();

        AttachmentResponse result = enricher.attachment(new AttachmentResponse(1L, "THREAD", THREAD_ID, "k",
                "doc.pdf", 1024L, "application/pdf", AUTHOR_ID, null), VIEWER_ID);

        assertThat(result.getCreatedBy()).isNull();
        assertThat(result.getAnonymous()).isTrue();
        assertThat(result.getIsMine()).isFalse();
        assertThat(result.getCanDelete()).isFalse();
    }

    @Test
    @DisplayName("名無しの人のリアクションは userId が null")
    void 名無しのリアクションはuserIdがnull() {
        givenAnonymousAuthor();

        ReactionResponse result = enricher.reactions(List.of(
                new ReactionResponse(1L, "THREAD", THREAD_ID, AUTHOR_ID, "👍", null))).get(0);

        assertThat(result.getUserId()).isNull();
        assertThat(result.getAnonymous()).isTrue();
    }
}
