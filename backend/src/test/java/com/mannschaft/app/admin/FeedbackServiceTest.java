package com.mannschaft.app.admin;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.admin.dto.CreateFeedbackRequest;
import com.mannschaft.app.admin.dto.FeedbackRespondRequest;
import com.mannschaft.app.admin.dto.FeedbackResponse;
import com.mannschaft.app.admin.dto.FeedbackStatusRequest;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.entity.FeedbackVoteEntity;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.admin.repository.FeedbackVoteRepository;
import com.mannschaft.app.admin.service.FeedbackService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link FeedbackService} の単体テスト。
 * フィードバック投稿・回答・投票操作を検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("FeedbackService 単体テスト")
class FeedbackServiceTest {

    @Mock
    private FeedbackSubmissionRepository feedbackRepository;

    @Mock
    private FeedbackVoteRepository voteRepository;

    @Mock
    private AccessControlService accessControlService;

    @InjectMocks
    private FeedbackService service;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long FEEDBACK_ID = 1L;
    private static final Long USER_ID = 100L;
    private static final Long ADMIN_ID = 200L;
    /** ログ本文の他の数字と紛れない桁の利用者 ID。 */
    private static final Long OTHER_USER_ID = 926_122_599L;

    private FeedbackSubmissionEntity createOpenFeedback() {
        return FeedbackSubmissionEntity.builder()
                .scopeType("TEAM")
                .scopeId(10L)
                .category("IMPROVEMENT")
                .title("UI改善の提案")
                .body("ダッシュボードのレイアウトを改善してほしい")
                .isAnonymous(false)
                .submittedBy(USER_ID)
                .status(FeedbackStatus.OPEN)
                .build();
    }

    private FeedbackSubmissionEntity createRespondedFeedback() {
        FeedbackSubmissionEntity entity = createOpenFeedback();
        entity.respond("対応します", ADMIN_ID, true);
        return entity;
    }

    // ========================================
    // createFeedback
    // ========================================

    @Nested
    @DisplayName("createFeedback")
    class CreateFeedback {

        @Test
        @DisplayName("正常系: フィードバックが作成される")
        void 作成_正常_フィードバック保存() {
            // Given
            CreateFeedbackRequest req = new CreateFeedbackRequest(
                    "TEAM", 10L, "IMPROVEMENT", "UI改善の提案", "改善してほしい", false);
            FeedbackSubmissionEntity savedEntity = createOpenFeedback();

            given(feedbackRepository.save(any(FeedbackSubmissionEntity.class))).willReturn(savedEntity);
            given(voteRepository.countByFeedbackId(any())).willReturn(0L);

            // When
            FeedbackResponse result = service.createFeedback(req, USER_ID);

            // Then
            assertThat(result.getTitle()).isEqualTo("UI改善の提案");
            assertThat(result.getStatus()).isEqualTo("OPEN");
            assertThat(result.getVoteCount()).isZero();
            verify(accessControlService).checkMembership(USER_ID, 10L, "TEAM");
            verify(feedbackRepository).save(any(FeedbackSubmissionEntity.class));
        }

        @Test
        @DisplayName("正常系: isAnonymousがnullの場合falseがセットされる")
        void 作成_isAnonymousNull_falseセット() {
            // Given
            CreateFeedbackRequest req = new CreateFeedbackRequest(
                    "GENERAL", null, "BUG", "バグ報告", "ボタンが動かない", null);
            FeedbackSubmissionEntity savedEntity = createOpenFeedback();

            given(feedbackRepository.save(any(FeedbackSubmissionEntity.class))).willReturn(savedEntity);
            given(voteRepository.countByFeedbackId(any())).willReturn(0L);

            // When
            service.createFeedback(req, USER_ID);

            // Then
            verify(feedbackRepository).save(any(FeedbackSubmissionEntity.class));
        }
    }

    // ========================================
    // 匿名の投稿者
    // ========================================

    @Nested
    @DisplayName("匿名の投稿者を応答・ログに出さない")
    class Anonymity {

        private final Logger logger = (Logger) LoggerFactory.getLogger(FeedbackService.class);
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
        private Level originalLevel;

        @BeforeEach
        void attachAppender() {
            originalLevel = logger.getLevel();
            logger.setLevel(Level.DEBUG);
            appender.start();
            logger.addAppender(appender);
        }

        @AfterEach
        void detachAppender() {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
        }

        @Test
        @DisplayName("匿名の投稿ログに投稿者 ID が出ない（投稿自体は記録される）")
        void 匿名の投稿ログにIDが出ない() {
            create(true);

            assertThat(messages()).anyMatch(m -> m.contains("フィードバック投稿"));
            assertThat(messages()).noneMatch(m -> m.contains(OTHER_USER_ID.toString()));
        }

        @Test
        @DisplayName("非匿名の投稿ログには投稿者 ID が出る")
        void 非匿名の投稿ログにはIDが出る() {
            create(false);

            assertThat(messages()).anyMatch(m -> m.contains(OTHER_USER_ID.toString()));
        }

        @Test
        @DisplayName("投票・取消のログに利用者 ID が出ない（非公開の意見に投票できる非管理者は投稿者本人だけなので結び付く）")
        void 投票ログにIDが出ない() {
            FeedbackSubmissionEntity entity = createOpenFeedback().toBuilder()
                    .isAnonymous(true).submittedBy(OTHER_USER_ID).build();
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(entity));
            given(voteRepository.existsByFeedbackIdAndUserId(FEEDBACK_ID, OTHER_USER_ID)).willReturn(false, true);

            service.vote(FEEDBACK_ID, OTHER_USER_ID);
            service.unvote(FEEDBACK_ID, OTHER_USER_ID);

            assertThat(messages()).hasSize(2).noneMatch(m -> m.contains(OTHER_USER_ID.toString()));
        }

        @ParameterizedTest(name = "isAnonymous={0} → submittedBy={1}")
        @CsvSource(value = {"false,100", "true,null", "null,null"}, nullValues = "null")
        @DisplayName("応答の submittedBy は isAnonymous が明確に false のときだけ入る（不明は匿名扱い）")
        void 応答の投稿者ID(Boolean anonymous, Long expected) {
            Pageable pageable = PageRequest.of(0, 10);
            FeedbackSubmissionEntity entity = createOpenFeedback().toBuilder().isAnonymous(anonymous).build();
            given(feedbackRepository.findBySubmittedByOrderByCreatedAtDesc(USER_ID, pageable))
                    .willReturn(new PageImpl<>(List.of(entity)));
            given(voteRepository.countByFeedbackIds(any())).willReturn(List.of());

            FeedbackResponse response = service.getMyFeedbacks(USER_ID, pageable).getContent().getFirst();

            assertThat(response.getSubmittedBy()).isEqualTo(expected);
        }

        private void create(boolean anonymous) {
            given(feedbackRepository.save(any(FeedbackSubmissionEntity.class)))
                    .willAnswer(invocation -> invocation.getArgument(0));
            service.createFeedback(
                    new CreateFeedbackRequest("GENERAL", null, "IDEA", "題", "本文", anonymous), OTHER_USER_ID);
        }

        private List<String> messages() {
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        }
    }

    // ========================================
    // getFeedbacks
    // ========================================

    @Nested
    @DisplayName("getFeedbacks")
    class GetFeedbacks {

        @Test
        @DisplayName("正常系: ステータス指定ありでフィードバック一覧が返却される")
        void 取得_ステータス指定_一覧返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            FeedbackSubmissionEntity entity = createOpenFeedback();
            Page<FeedbackSubmissionEntity> page = new PageImpl<>(List.of(entity));

            given(feedbackRepository.findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDescIdDesc(
                    eq("TEAM"), eq(10L), eq(FeedbackStatus.OPEN), eq(pageable))).willReturn(page);
            given(voteRepository.countByFeedbackIds(any())).willReturn(List.of());

            // When
            Page<FeedbackResponse> result = service.getFeedbacks("TEAM", 10L, "OPEN", pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: ステータス指定なしで全件取得される")
        void 取得_ステータスなし_全件返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            Page<FeedbackSubmissionEntity> page = new PageImpl<>(List.of(createOpenFeedback()));

            given(feedbackRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDescIdDesc(
                    "TEAM", 10L, pageable)).willReturn(page);
            given(voteRepository.countByFeedbackIds(any())).willReturn(List.of());

            // When
            Page<FeedbackResponse> result = service.getFeedbacks("TEAM", 10L, null, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("正常系: ステータスが空文字の場合全件取得される")
        void 取得_ステータス空文字_全件返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            Page<FeedbackSubmissionEntity> page = new PageImpl<>(List.of(createOpenFeedback()));

            given(feedbackRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDescIdDesc(
                    "TEAM", 10L, pageable)).willReturn(page);
            given(voteRepository.countByFeedbackIds(any())).willReturn(List.of());

            // When
            Page<FeedbackResponse> result = service.getFeedbacks("TEAM", 10L, "  ", pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("異常系: 無効なステータス文字列でADMIN_FB_008例外")
        void 取得_無効ステータス_例外() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);

            // When / Then
            assertThatThrownBy(() -> service.getFeedbacks("TEAM", 10L, "INVALID_STATUS", pageable))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_008"));
        }
    }

    // ========================================
    // getMyFeedbacks
    // ========================================

    @Nested
    @DisplayName("getMyFeedbacks")
    class GetMyFeedbacks {

        @Test
        @DisplayName("正常系: 自分のフィードバック一覧が返却される")
        void 取得_自分_一覧返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            Page<FeedbackSubmissionEntity> page = new PageImpl<>(List.of(createOpenFeedback()));

            given(feedbackRepository.findBySubmittedByOrderByCreatedAtDesc(USER_ID, pageable)).willReturn(page);
            given(voteRepository.countByFeedbackIds(any())).willReturn(List.of());

            // When
            Page<FeedbackResponse> result = service.getMyFeedbacks(USER_ID, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }
    }

    // ========================================
    // respondToFeedback
    // ========================================

    @Nested
    @DisplayName("respondToFeedback")
    class RespondToFeedback {

        @Test
        @DisplayName("正常系: フィードバックに回答される")
        void 回答_正常_回答保存() {
            // Given
            FeedbackRespondRequest req = new FeedbackRespondRequest("ご提案ありがとうございます。対応します。", true);
            FeedbackSubmissionEntity entity = createOpenFeedback();

            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(entity));
            given(feedbackRepository.save(any(FeedbackSubmissionEntity.class))).willReturn(entity);
            given(voteRepository.countByFeedbackId(any())).willReturn(5L);

            // When
            FeedbackResponse result = service.respondToFeedback(FEEDBACK_ID, req, ADMIN_ID);

            // Then
            assertThat(result.getStatus()).isEqualTo("RESPONDED");
            assertThat(result.getAdminResponse()).isEqualTo("ご提案ありがとうございます。対応します。");
            assertThat(result.getRespondedBy()).isEqualTo(ADMIN_ID);
            assertThat(result.getVoteCount()).isEqualTo(5L);
            verify(feedbackRepository).save(entity);
        }

        @Test
        @DisplayName("異常系: フィードバック不在でADMIN_FB_003例外")
        void 回答_フィードバック不在_例外() {
            // Given
            FeedbackRespondRequest req = new FeedbackRespondRequest("回答", null);
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> service.respondToFeedback(FEEDBACK_ID, req, ADMIN_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_003"));
        }

        @Test
        @DisplayName("異常系: 既に回答済みでADMIN_FB_004例外")
        void 回答_既に回答済み_例外() {
            // Given
            FeedbackRespondRequest req = new FeedbackRespondRequest("再回答", null);
            FeedbackSubmissionEntity entity = createRespondedFeedback();

            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(entity));

            // When / Then
            assertThatThrownBy(() -> service.respondToFeedback(FEEDBACK_ID, req, ADMIN_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_004"));
        }
    }

    // ========================================
    // updateFeedbackStatus
    // ========================================

    @Nested
    @DisplayName("updateFeedbackStatus")
    class UpdateFeedbackStatus {

        @Test
        @DisplayName("正常系: ステータスが変更される")
        void 変更_正常_ステータス更新() {
            // Given
            FeedbackStatusRequest req = new FeedbackStatusRequest("IN_PROGRESS");
            FeedbackSubmissionEntity entity = createOpenFeedback();

            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(entity));
            given(feedbackRepository.save(any(FeedbackSubmissionEntity.class))).willReturn(entity);
            given(voteRepository.countByFeedbackId(any())).willReturn(0L);

            // When
            FeedbackResponse result = service.updateFeedbackStatus(FEEDBACK_ID, req);

            // Then
            assertThat(result.getStatus()).isEqualTo("IN_PROGRESS");
            verify(feedbackRepository).save(entity);
        }

        @Test
        @DisplayName("異常系: フィードバック不在でADMIN_FB_003例外")
        void 変更_フィードバック不在_例外() {
            // Given
            FeedbackStatusRequest req = new FeedbackStatusRequest("CLOSED");
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> service.updateFeedbackStatus(FEEDBACK_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_003"));
        }

        @Test
        @DisplayName("異常系: 無効なステータス文字列でADMIN_FB_008例外")
        void 変更_無効ステータス_例外() {
            // Given
            FeedbackStatusRequest req = new FeedbackStatusRequest("INVALID");
            FeedbackSubmissionEntity entity = createOpenFeedback();
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(entity));

            // When / Then
            assertThatThrownBy(() -> service.updateFeedbackStatus(FEEDBACK_ID, req))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_008"));
        }
    }

    // ========================================
    // vote
    // ========================================

    @Nested
    @DisplayName("vote")
    class Vote {

        @Test
        @DisplayName("正常系: フィードバックに投票される")
        void 投票_正常_投票保存() {
            // Given
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(createOpenFeedback()));
            given(voteRepository.existsByFeedbackIdAndUserId(FEEDBACK_ID, USER_ID)).willReturn(false);

            // When
            service.vote(FEEDBACK_ID, USER_ID);

            // Then
            verify(voteRepository).save(any(FeedbackVoteEntity.class));
        }

        @Test
        @DisplayName("異常系: フィードバック不在でADMIN_FB_003例外")
        void 投票_フィードバック不在_例外() {
            // Given
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.empty());

            // When / Then
            assertThatThrownBy(() -> service.vote(FEEDBACK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_003"));
        }

        @Test
        @DisplayName("異常系: 既に投票済みでADMIN_FB_005例外")
        void 投票_既に投票済み_例外() {
            // Given
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(createOpenFeedback()));
            given(voteRepository.existsByFeedbackIdAndUserId(FEEDBACK_ID, USER_ID)).willReturn(true);

            // When / Then
            assertThatThrownBy(() -> service.vote(FEEDBACK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_005"));
        }

        @Test
        @DisplayName("異常系: 見られない人には、投票済みでも重複（409）より先に不在（ADMIN_FB_003）を返す")
        void 投票_見られない人_重複判定より先に不在() {
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(createOpenFeedback()));

            assertThatThrownBy(() -> service.vote(FEEDBACK_ID, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_003"));
            verifyNoInteractions(voteRepository);
        }

        @Test
        @DisplayName("異常系: 未知の宛先種別は在籍判定（enum 変換）へ渡さず不在にする")
        void 投票_未知の宛先種別_不在() {
            FeedbackSubmissionEntity entity = createRespondedFeedback().toBuilder().scopeType("PLATFORM").build();
            given(feedbackRepository.findById(FEEDBACK_ID)).willReturn(Optional.of(entity));

            assertThatThrownBy(() -> service.vote(FEEDBACK_ID, OTHER_USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_003"));
            verifyNoInteractions(accessControlService, voteRepository);
        }
    }

    // ========================================
    // unvote
    // ========================================

    @Nested
    @DisplayName("unvote")
    class Unvote {

        @Test
        @DisplayName("正常系: 投票が取り消される")
        void 投票取消_正常_投票削除() {
            // Given
            given(voteRepository.existsByFeedbackIdAndUserId(FEEDBACK_ID, USER_ID)).willReturn(true);

            // When
            service.unvote(FEEDBACK_ID, USER_ID);

            // Then
            verify(voteRepository).deleteByFeedbackIdAndUserId(FEEDBACK_ID, USER_ID);
        }

        @Test
        @DisplayName("異常系: 投票不在でADMIN_FB_006例外")
        void 投票取消_投票不在_例外() {
            // Given
            given(voteRepository.existsByFeedbackIdAndUserId(FEEDBACK_ID, USER_ID)).willReturn(false);

            // When / Then
            assertThatThrownBy(() -> service.unvote(FEEDBACK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("ADMIN_FB_006"));
        }
    }
}
