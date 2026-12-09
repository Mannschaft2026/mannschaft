package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogReactionResponse;
import com.mannschaft.app.cms.repository.BlogPostReactionRepository;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("BlogReactionService（CMP-261125-2120 みたよ！は読取の門を通ってから書く）")
class BlogReactionServiceTest {

    private static final Long POST_ID = 100L;
    private static final Long USER_ID = 7L;

    @Mock
    private BlogPostReactionRepository reactionRepository;
    @Mock
    private BlogPostIdReadGate postIdReadGate;
    @Mock
    private BlogReactionWriter reactionWriter;

    @InjectMocks
    private BlogReactionService service;

    @Test
    @DisplayName("追加: 門を通してから書き、件数を返す")
    void add_passesGateThenWrites() {
        given(reactionWriter.add(POST_ID, USER_ID)).willReturn(3L);

        BlogReactionResponse response = service.addReaction(POST_ID, USER_ID);

        InOrder order = inOrder(postIdReadGate, reactionWriter);
        order.verify(postIdReadGate).assertReadableById(POST_ID, USER_ID);
        order.verify(reactionWriter).add(POST_ID, USER_ID);
        assertThat(response.isMitayo()).isTrue();
        assertThat(response.getMitayoCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("追加: 門が拒否（不存在と同一の CMS_001）すれば書かない")
    void add_gateDenied_doesNotWrite() {
        willThrow(new BusinessException(CmsErrorCode.POST_NOT_FOUND))
                .given(postIdReadGate).assertReadableById(POST_ID, USER_ID);

        assertThatThrownBy(() -> service.addReaction(POST_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
        verifyNoInteractions(reactionWriter);
    }

    @Test
    @DisplayName("削除: 門が拒否すれば 過去に付けた みたよ！ があっても消さない")
    void remove_gateDenied_doesNotWrite() {
        willThrow(new BusinessException(CmsErrorCode.POST_NOT_FOUND))
                .given(postIdReadGate).assertReadableById(POST_ID, USER_ID);

        assertThatThrownBy(() -> service.removeReaction(POST_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CmsErrorCode.POST_NOT_FOUND);
        verifyNoInteractions(reactionWriter);
    }

    @Test
    @DisplayName("削除: 門を通してから消し、件数を返す")
    void remove_passesGateThenWrites() {
        given(reactionWriter.remove(POST_ID, USER_ID)).willReturn(0L);

        BlogReactionResponse response = service.removeReaction(POST_ID, USER_ID);

        InOrder order = inOrder(postIdReadGate, reactionWriter);
        order.verify(postIdReadGate).assertReadableById(POST_ID, USER_ID);
        order.verify(reactionWriter).remove(POST_ID, USER_ID);
        assertThat(response.isMitayo()).isFalse();
        assertThat(response.getMitayoCount()).isZero();
    }
}
