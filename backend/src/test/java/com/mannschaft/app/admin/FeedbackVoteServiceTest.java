package com.mannschaft.app.admin;

import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity.FeedbackSubmissionEntityBuilder;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.admin.service.FeedbackService;
import com.mannschaft.app.admin.service.FeedbackVoteService;
import com.mannschaft.app.admin.service.GeneralFeedbackOperatorAccess;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link FeedbackVoteService} の単体テスト。立場ごとの可否の網羅は {@link FeedbackVisibilityContractIT}（実 MySQL）が持ち、
 * ここでは判定の組み立て（拒否時に保存へ進まない・壊れた宛先を権限判定へ渡さない）を固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FeedbackVoteService 単体テスト")
class FeedbackVoteServiceTest {

    private static final Long FEEDBACK_ID = 1L;
    private static final Long SUBMITTER_ID = 100L;
    private static final Long VIEWER_ID = 200L;

    @Mock private FeedbackSubmissionRepository feedbackRepository;
    @Mock private FeedbackService feedbackService;
    @Mock private AccessControlService accessControlService;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private GeneralFeedbackOperatorAccess generalFeedbackOperatorAccess;

    @InjectMocks private FeedbackVoteService service;

    @Test
    @DisplayName("公開回答付きのチーム宛てに在籍メンバーが投票すると保存へ進む")
    void 公開回答付きは在籍メンバーが投票できる() {
        givenFeedback(responded("TEAM", 10L));
        given(accessControlService.isAdminOrAbove(VIEWER_ID, 10L, "TEAM")).willReturn(false);
        given(scopeContentAccessGate.isMemberForWrite(VIEWER_ID, 10L, "TEAM")).willReturn(true);

        service.vote(FEEDBACK_ID, VIEWER_ID);

        verify(feedbackService).vote(FEEDBACK_ID, VIEWER_ID);
    }

    @Test
    @DisplayName("見られない人は、投票済みの判定（保存側）へ進む前に不在（ADMIN_FB_003）になる")
    void 見られない人は保存側へ進まない() {
        givenFeedback(open("TEAM", 10L));
        given(accessControlService.isAdminOrAbove(VIEWER_ID, 10L, "TEAM")).willReturn(false);

        assertNotFound(VIEWER_ID);
        // 公開回答が無ければ在籍は根拠にならない。運営の判定はチーム宛てでは呼ばない
        verifyNoInteractions(scopeContentAccessGate, generalFeedbackOperatorAccess);
    }

    @Test
    @DisplayName("フィードバックが無ければ不在（ADMIN_FB_003）になる")
    void 不在() {
        given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.empty());

        assertNotFound(VIEWER_ID);
    }

    @ParameterizedTest(name = "scopeType={0} scopeId={1}")
    @CsvSource(value = {"PLATFORM,null", "COMMITTEE,10", "TEAM,null", "null,10", "GENERAL,10"}, nullValues = "null")
    @DisplayName("宛先が壊れた行は、投稿者本人でも権限判定（未知の種別で例外）へ渡さず不在にする")
    void 壊れた宛先は権限判定へ渡さない(String scopeType, Long scopeId) {
        givenFeedback(responded(scopeType, scopeId));

        assertNotFound(SUBMITTER_ID);
        verifyNoInteractions(accessControlService, scopeContentAccessGate, generalFeedbackOperatorAccess);
    }

    private void assertNotFound(Long userId) {
        assertThatThrownBy(() -> service.vote(FEEDBACK_ID, userId))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                        .isEqualTo("ADMIN_FB_003"));
        verifyNoInteractions(feedbackService);
    }

    private void givenFeedback(FeedbackSubmissionEntityBuilder<?, ?> builder) {
        given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(builder.build()));
    }

    private static FeedbackSubmissionEntityBuilder<?, ?> open(String scopeType, Long scopeId) {
        return FeedbackSubmissionEntity.builder().scopeType(scopeType).scopeId(scopeId)
                .category("IDEA").title("題").body("本文").submittedBy(SUBMITTER_ID);
    }

    private static FeedbackSubmissionEntityBuilder<?, ?> responded(String scopeType, Long scopeId) {
        return open(scopeType, scopeId).status(FeedbackStatus.RESPONDED).adminResponse("回答")
                .respondedBy(VIEWER_ID).respondedAt(LocalDateTime.of(2026, 12, 1, 10, 0)).isPublicResponse(true);
    }
}
