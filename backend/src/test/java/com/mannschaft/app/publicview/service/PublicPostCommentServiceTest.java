package com.mannschaft.app.publicview.service;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.publicview.entity.PublicPostCommentEntity;
import com.mannschaft.app.publicview.repository.PublicPostCommentRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("PublicPostCommentService のコメント行取得")
class PublicPostCommentServiceTest {

    private static final Long POST_ID = 10L;

    @Mock
    private PublicPostCommentRepository commentRepository;
    @Mock
    private BlogPostRepository blogPostRepository;
    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private PublicPostCommentService service;

    @Test
    @DisplayName("空ページでも著者を照会せず、ページ情報を保つ")
    void getComments_emptyPage_doesNotQueryAuthors() {
        Pageable pageable = PageRequest.of(1, 20);
        givenPublicPost();
        given(commentRepository.findActiveByPostId(POST_ID, pageable))
                .willReturn(new PageImpl<>(List.of(), pageable, 0));

        Page<PublicPostCommentRow> result = service.getComments(POST_ID, pageable);

        assertThat(result.getContent()).isEmpty();
        assertThat(result.getNumber()).isEqualTo(1);
        assertThat(result.getSize()).isEqualTo(20);
        assertThat(result.getTotalElements()).isZero();
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("CMP-261218-1621: コメント行は取引の中で著者を照会せず（auth を呼ばない）、順序とページ情報を保って作者 ID を渡す")
    void getComments_multipleComments_keepsOrderAndPageWithoutAuthorLookup() {
        Pageable pageable = PageRequest.of(2, 3);
        PublicPostCommentEntity first = comment(101L, "first");
        PublicPostCommentEntity second = comment(202L, "second");
        PublicPostCommentEntity third = comment(101L, "third");
        givenPublicPost();
        given(commentRepository.findActiveByPostId(POST_ID, pageable))
                .willReturn(new PageImpl<>(List.of(first, second, third), pageable, 10));

        Page<PublicPostCommentRow> result = service.getComments(POST_ID, pageable);

        verifyNoInteractions(userRepository);
        assertThat(result.getContent()).extracting(PublicPostCommentRow::content)
                .containsExactly("first", "second", "third");
        assertThat(result.getContent()).extracting(PublicPostCommentRow::authorId)
                .containsExactly(101L, 202L, 101L);
        assertThat(result.getContent()).extracting(PublicPostCommentRow::commentId)
                .containsExactly(first.getId().toString(), second.getId().toString(), third.getId().toString());
        assertThat(result.getNumber()).isEqualTo(2);
        assertThat(result.getSize()).isEqualTo(3);
        assertThat(result.getTotalElements()).isEqualTo(10);
    }

    @Test
    @DisplayName("公開コメントの対象外の記事（非公開チーム・非公開・不在）はコメント一覧も不在の記事と同一応答にする")
    void getComments_notCommentablePost_throwsPublic008() {
        given(blogPostRepository.isPubliclyCommentable(POST_ID)).willReturn(false);

        assertThatThrownBy(() -> service.getComments(POST_ID, PageRequest.of(0, 20)))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
        verifyNoInteractions(commentRepository, userRepository);
    }

    private void givenPublicPost() {
        given(blogPostRepository.isPubliclyCommentable(POST_ID)).willReturn(true);
    }

    private PublicPostCommentEntity comment(Long authorId, String content) {
        PublicPostCommentEntity comment = PublicPostCommentEntity.create(POST_ID, authorId, content, null);
        comment.setId(UUID.randomUUID());
        return comment;
    }
}
