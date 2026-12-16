package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.entity.BlogPostReactionEntity;
import com.mannschaft.app.cms.repository.BlogPostReactionRepository;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("BlogReactionWriter（CMP-261125-2120 みたよ！の書込）")
class BlogReactionWriterTest {

    private static final Long POST_ID = 100L;
    private static final Long USER_ID = 7L;

    @Mock
    private BlogPostReactionRepository reactionRepository;

    @InjectMocks
    private BlogReactionWriter writer;

    @Test
    @DisplayName("追加: 未追加なら保存して追加後の件数を返す")
    void add_保存して件数を返す() {
        given(reactionRepository.existsByBlogPostIdAndUserId(POST_ID, USER_ID)).willReturn(false);
        given(reactionRepository.countByBlogPostId(POST_ID)).willReturn(3L);

        long count = writer.add(POST_ID, USER_ID);

        assertThat(count).isEqualTo(3L);
        ArgumentCaptor<BlogPostReactionEntity> saved = ArgumentCaptor.forClass(BlogPostReactionEntity.class);
        verify(reactionRepository).save(saved.capture());
        assertThat(saved.getValue().getBlogPostId()).isEqualTo(POST_ID);
        assertThat(saved.getValue().getUserId()).isEqualTo(USER_ID);
    }

    @Test
    @DisplayName("追加: 既に追加済みなら CMS_021 で保存しない")
    void add_既にあれば保存しない() {
        given(reactionRepository.existsByBlogPostIdAndUserId(POST_ID, USER_ID)).willReturn(true);

        assertThatThrownBy(() -> writer.add(POST_ID, USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.REACTION_ALREADY_EXISTS));

        verify(reactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("削除: 追加済みなら削除して削除後の件数を返す")
    void remove_削除して件数を返す() {
        given(reactionRepository.existsByBlogPostIdAndUserId(POST_ID, USER_ID)).willReturn(true);
        given(reactionRepository.countByBlogPostId(POST_ID)).willReturn(2L);

        long count = writer.remove(POST_ID, USER_ID);

        assertThat(count).isEqualTo(2L);
        verify(reactionRepository).deleteByBlogPostIdAndUserId(POST_ID, USER_ID);
    }

    @Test
    @DisplayName("削除: 未追加なら CMS_022 で削除しない")
    void remove_無ければ削除しない() {
        given(reactionRepository.existsByBlogPostIdAndUserId(POST_ID, USER_ID)).willReturn(false);

        assertThatThrownBy(() -> writer.remove(POST_ID, USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.REACTION_NOT_FOUND));

        verify(reactionRepository, never()).deleteByBlogPostIdAndUserId(any(), any());
    }
}
