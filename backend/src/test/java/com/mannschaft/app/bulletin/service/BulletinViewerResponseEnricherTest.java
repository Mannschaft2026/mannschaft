package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.AttachmentResponse;
import com.mannschaft.app.bulletin.dto.ReactionResponse;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.membership.authorship.AuthorView;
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
import static org.mockito.Mockito.mock;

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

    private ThreadResponse threadBy(long authorId, String sourceType) {
        return ThreadResponse.builder().id(THREAD_ID).scopeType("TEAM").scopeId(TEAM_ID)
                .rawAuthorId(authorId).sourceType(sourceType).isLocked(false).build();
    }

    private void givenNamedAuthor(long authorId) {
        BulletinAuthorViews.Authors authors = mock(BulletinAuthorViews.Authors.class);
        given(authors.get(ScopeType.TEAM, TEAM_ID, authorId))
                .willReturn(AuthorView.named(authorId, "作成者", null));
        given(authorViews.resolve(any())).willReturn(authors);
    }

    @Test
    @DisplayName("安否確認由来（SAFETY_CHECK）のスレッドは、作成者本人にも canDelete=false（設計書 §6 の手動削除不可）")
    void 安否確認由来のスレッドは本人にも削除不可() {
        givenNamedAuthor(VIEWER_ID);

        ThreadResponse result = enricher.thread(threadBy(VIEWER_ID, "SAFETY_CHECK"), VIEWER_ID);

        assertThat(result.getIsMine()).isTrue();
        assertThat(result.getCanDelete()).isFalse();
    }

    @Test
    @DisplayName("安否確認由来（SAFETY_CHECK）のスレッドは、内容を管理できる閲覧者にも canDelete=false")
    void 安否確認由来のスレッドは管理者にも削除不可() {
        givenNamedAuthor(AUTHOR_ID);

        ThreadResponse result = enricher.thread(threadBy(AUTHOR_ID, "SAFETY_CHECK"), VIEWER_ID);

        assertThat(result.getIsMine()).isFalse();
        assertThat(result.getCanDelete()).isFalse();
    }

    @Test
    @DisplayName("手動のスレッドは作成者本人なら canDelete=true（安否確認だけが削除不可）")
    void 手動のスレッドは本人なら削除可() {
        givenNamedAuthor(VIEWER_ID);

        ThreadResponse result = enricher.thread(threadBy(VIEWER_ID, null), VIEWER_ID);

        assertThat(result.getIsMine()).isTrue();
        assertThat(result.getCanDelete()).isTrue();
    }
}
