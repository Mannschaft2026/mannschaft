package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.safetycheck.dto.CreateSafetyCheckRequest;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResponse;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultsResponse;
import com.mannschaft.app.safetycheck.dto.SafetyResponseResponse;
import com.mannschaft.app.safetycheck.dto.UnrespondedUserResponse;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.entity.SafetyCheckTemplateEntity;
import com.mannschaft.app.safetycheck.entity.SafetyResponseEntity;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationEvent;
import com.mannschaft.app.safetycheck.event.SafetyCheckNotificationKind;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import com.mannschaft.app.safetycheck.repository.SafetyCheckTemplateRepository;
import com.mannschaft.app.safetycheck.repository.SafetyResponseRepository;
import com.mannschaft.app.safetycheck.service.SafetyCheckAudienceResolver;
import com.mannschaft.app.safetycheck.service.SafetyCheckProfileAssembler;
import com.mannschaft.app.safetycheck.service.SafetyCheckService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link SafetyCheckService} の単体テスト。
 * 安否確認の発信・クローズ・結果集計・リマインドを検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SafetyCheckService 単体テスト")
class SafetyCheckServiceTest {

    @Mock
    private SafetyCheckRepository safetyCheckRepository;

    @Mock
    private SafetyResponseRepository safetyResponseRepository;

    @Mock
    private SafetyCheckTemplateRepository templateRepository;

    @Mock
    private SafetyCheckMapper mapper;

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    @Mock
    private SafetyCheckAudienceResolver audienceResolver;

    @Mock
    private SafetyCheckProfileAssembler profileAssembler;

    /**
     * Issue #2834 / CMP-056 第1群ロットA: 付随通知は業務トランザクションの外で発火させるため、
     * サービスは {@code NotificationHelper} を直接持たずイベントを publish するだけになった
     * （i18n 依存 {@code UserLocaleCache} / {@code MessageSource} も配送リスナー側へ移動）。
     */
    @Mock
    private ApplicationEventPublisher eventPublisher;

    @InjectMocks
    private SafetyCheckService safetyCheckService;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long SAFETY_CHECK_ID = 100L;
    private static final Long SCOPE_ID = 1L;
    private static final Long USER_ID = 10L;
    private static final Long TEMPLATE_ID = 50L;

    private static final LocalDateTime ACTIVATED_AT = LocalDateTime.of(2026, 12, 25, 9, 0);

    private SafetyCheckEntity createActiveCheck() {
        SafetyCheckEntity entity = SafetyCheckEntity.builder()
                .scopeType(SafetyCheckScopeType.TEAM)
                .scopeId(SCOPE_ID)
                .title("地震発生")
                .message("安否を報告してください")
                .isDrill(false)
                .status(SafetyCheckStatus.ACTIVE)
                .reminderIntervalMinutes(30)
                .totalTargetCount(10)
                .createdBy(USER_ID)
                .createdAt(ACTIVATED_AT)
                .build();
        return entity;
    }

    private SafetyCheckEntity createClosedCheck() {
        SafetyCheckEntity entity = createActiveCheck();
        entity.close(USER_ID);
        return entity;
    }

    private SafetyCheckResponse createCheckResponse() {
        return new SafetyCheckResponse(
                SAFETY_CHECK_ID, "TEAM", SCOPE_ID, "地震発生",
                "安否を報告してください", false, "ACTIVE", 30,
                10, USER_ID, null, null, LocalDateTime.now(), null, null);
    }

    private SafetyCheckTemplateEntity createTemplateEntity() {
        return SafetyCheckTemplateEntity.builder()
                .scopeType(SafetyCheckScopeType.TEAM)
                .scopeId(SCOPE_ID)
                .templateName("地震テンプレート")
                .title("地震発生テンプレ")
                .message("テンプレートメッセージ")
                .reminderIntervalMinutes(15)
                .build();
    }

    // ========================================
    // createSafetyCheck
    // ========================================

    @Nested
    @DisplayName("createSafetyCheck")
    class CreateSafetyCheck {

        @Test
        @DisplayName("安否確認発信_正常_レスポンス返却")
        void 安否確認発信_正常_レスポンス返却() {
            // Given
            CreateSafetyCheckRequest req = new CreateSafetyCheckRequest(
                    "地震発生", "安否を報告してください", "TEAM", SCOPE_ID,
                    false, 30, null);
            SafetyCheckEntity savedEntity = createActiveCheck();
            SafetyCheckResponse response = createCheckResponse();

            given(safetyCheckRepository.save(any(SafetyCheckEntity.class))).willReturn(savedEntity);
            given(audienceResolver.resolveTargetUserIds(SafetyCheckScopeType.TEAM, SCOPE_ID))
                    .willReturn(List.of(1L, 2L, 3L));
            given(mapper.toSafetyCheckResponse(savedEntity)).willReturn(response);

            // When
            SafetyCheckResponse result = safetyCheckService.createSafetyCheck(req, USER_ID);

            // Then
            assertThat(result).isNotNull();
            assertThat(result.getTitle()).isEqualTo("地震発生");
            assertThat(result.getRespondedCount()).isZero();
            assertThat(result.getMyResponse()).isNull();
            assertThat(savedEntity.getTotalTargetCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("AC-14: 発動の通知は対象者全員を宛先に publish する（分母と同じ集合・訓練の印つき）")
        void 安否確認発信_対象者全員へ通知イベント() {
            CreateSafetyCheckRequest req = new CreateSafetyCheckRequest(
                    "地震訓練", null, "TEAM", SCOPE_ID, true, null, null);
            given(safetyCheckRepository.save(any(SafetyCheckEntity.class))).willAnswer(inv -> inv.getArgument(0));
            given(audienceResolver.resolveTargetUserIds(SafetyCheckScopeType.TEAM, SCOPE_ID))
                    .willReturn(List.of(1L, 2L, 3L));
            given(mapper.toSafetyCheckResponse(any())).willReturn(createCheckResponse());

            safetyCheckService.createSafetyCheck(req, USER_ID);

            verify(eventPublisher).publishEvent(new SafetyCheckNotificationEvent(
                    SafetyCheckNotificationKind.ACTIVATED, null, "地震訓練", true, "TEAM", SCOPE_ID, USER_ID,
                    List.of(1L, 2L, 3L)));
        }

        @Test
        @DisplayName("安否確認発信_テンプレートからデフォルト値適用")
        void 安否確認発信_テンプレートからデフォルト値適用() {
            // Given
            CreateSafetyCheckRequest req = new CreateSafetyCheckRequest(
                    null, null, "TEAM", SCOPE_ID,
                    false, null, TEMPLATE_ID);
            SafetyCheckTemplateEntity template = createTemplateEntity();
            SafetyCheckEntity savedEntity = createActiveCheck();
            SafetyCheckResponse response = createCheckResponse();

            given(templateRepository.findById(TEMPLATE_ID)).willReturn(Optional.of(template));
            given(safetyCheckRepository.save(any(SafetyCheckEntity.class))).willReturn(savedEntity);
            given(audienceResolver.resolveTargetUserIds(SafetyCheckScopeType.TEAM, SCOPE_ID))
                    .willReturn(List.of(1L, 2L, 3L));
            given(mapper.toSafetyCheckResponse(savedEntity)).willReturn(response);

            // When
            SafetyCheckResponse result = safetyCheckService.createSafetyCheck(req, USER_ID);

            // Then
            assertThat(result).isNotNull();
        }

        @Test
        @DisplayName("安否確認発信_テンプレート存在しない_BusinessException")
        void 安否確認発信_テンプレート存在しない_BusinessException() {
            // Given
            CreateSafetyCheckRequest req = new CreateSafetyCheckRequest(
                    "タイトル", "メッセージ", "TEAM", SCOPE_ID,
                    false, null, 999L);
            given(templateRepository.findById(999L)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.createSafetyCheck(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SafetyCheckErrorCode.TEMPLATE_NOT_FOUND));
        }

        @Test
        @DisplayName("安否確認発信_不正なスコープ種別_BusinessException")
        void 安否確認発信_不正なスコープ種別_BusinessException() {
            // Given
            CreateSafetyCheckRequest req = new CreateSafetyCheckRequest(
                    "タイトル", "メッセージ", "INVALID_SCOPE", SCOPE_ID,
                    false, null, null);

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.createSafetyCheck(req, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SafetyCheckErrorCode.INVALID_SCOPE_TYPE));
        }

        @Test
        @DisplayName("安否確認発信_ORGANIZATIONスコープ_正常")
        void 安否確認発信_ORGANIZATIONスコープ_正常() {
            // Given
            CreateSafetyCheckRequest req = new CreateSafetyCheckRequest(
                    "地震発生", "安否を報告してください", "ORGANIZATION", SCOPE_ID,
                    false, 30, null);
            SafetyCheckEntity savedEntity = SafetyCheckEntity.builder()
                    .scopeType(SafetyCheckScopeType.ORGANIZATION)
                    .scopeId(SCOPE_ID)
                    .title("地震発生")
                    .status(SafetyCheckStatus.ACTIVE)
                    .totalTargetCount(50)
                    .createdBy(USER_ID)
                    .build();
            SafetyCheckResponse response = createCheckResponse();

            given(safetyCheckRepository.save(any(SafetyCheckEntity.class))).willReturn(savedEntity);
            given(audienceResolver.resolveTargetUserIds(SafetyCheckScopeType.ORGANIZATION, SCOPE_ID))
                    .willReturn(List.of(4L, 5L));
            given(mapper.toSafetyCheckResponse(savedEntity)).willReturn(response);

            // When
            SafetyCheckResponse result = safetyCheckService.createSafetyCheck(req, USER_ID);

            // Then
            assertThat(result).isNotNull();
        }
    }

    // ========================================
    // listSafetyChecks
    // ========================================

    @Nested
    @DisplayName("listSafetyChecks")
    class ListSafetyChecks {

        @Test
        @DisplayName("安否確認一覧取得_ステータス指定_フィルタ結果返却")
        void 安否確認一覧取得_ステータス指定_フィルタ結果返却() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            SafetyCheckResponse response = createCheckResponse();
            Page<SafetyCheckEntity> page = new PageImpl<>(List.of(entity), PageRequest.of(0, 10), 1);
            given(safetyCheckRepository.findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDesc(
                    SafetyCheckScopeType.TEAM, SCOPE_ID, SafetyCheckStatus.ACTIVE, PageRequest.of(0, 10)))
                    .willReturn(page);
            given(mapper.toSafetyCheckResponse(entity)).willReturn(response);
            given(accessControlService.isMember(USER_ID, SCOPE_ID, "TEAM")).willReturn(true);

            // When
            Page<SafetyCheckResponse> result = safetyCheckService.listSafetyChecks(
                    "TEAM", SCOPE_ID, "ACTIVE", 0, 10, USER_ID);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }

        @Test
        @DisplayName("安否確認一覧取得_ステータス未指定_全件返却")
        void 安否確認一覧取得_ステータス未指定_全件返却() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            SafetyCheckResponse response = createCheckResponse();
            Page<SafetyCheckEntity> page = new PageImpl<>(List.of(entity), PageRequest.of(0, 10), 1);
            given(safetyCheckRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    SafetyCheckScopeType.TEAM, SCOPE_ID, PageRequest.of(0, 10)))
                    .willReturn(page);
            given(mapper.toSafetyCheckResponse(entity)).willReturn(response);
            given(accessControlService.isMember(USER_ID, SCOPE_ID, "TEAM")).willReturn(true);

            // When
            Page<SafetyCheckResponse> result = safetyCheckService.listSafetyChecks(
                    "TEAM", SCOPE_ID, null, 0, 10, USER_ID);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }
    }

    // ========================================
    // getSafetyCheck
    // ========================================

    @Nested
    @DisplayName("getSafetyCheck")
    class GetSafetyCheck {

        @Test
        @DisplayName("安否確認詳細取得_正常_レスポンス返却")
        void 安否確認詳細取得_正常_レスポンス返却() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            SafetyCheckResponse response = createCheckResponse();
            given(safetyCheckRepository.findById(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));
            given(mapper.toSafetyCheckResponse(entity)).willReturn(response);
            given(accessControlService.isMember(USER_ID, SCOPE_ID, "TEAM")).willReturn(true);

            // When
            SafetyCheckResponse result = safetyCheckService.getSafetyCheck(SAFETY_CHECK_ID, USER_ID);

            // Then
            assertThat(result.getTitle()).isEqualTo("地震発生");
        }

        @Test
        @DisplayName("安否確認詳細取得_存在しない_BusinessException")
        void 安否確認詳細取得_存在しない_BusinessException() {
            // Given
            given(safetyCheckRepository.findById(SAFETY_CHECK_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.getSafetyCheck(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
        }
    }

    // ========================================
    // closeSafetyCheck
    // ========================================

    @Nested
    @DisplayName("closeSafetyCheck")
    class CloseSafetyCheck {

        @Test
        @DisplayName("安否確認クローズ_正常_ステータスCLOSED")
        void 安否確認クローズ_正常_ステータスCLOSED() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            SafetyCheckResponse response = createCheckResponse();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));
            given(safetyCheckRepository.save(entity)).willReturn(entity);
            given(mapper.toSafetyCheckResponse(entity)).willReturn(response);

            // When
            safetyCheckService.closeSafetyCheck(SAFETY_CHECK_ID, USER_ID);

            // Then
            assertThat(entity.getStatus()).isEqualTo(SafetyCheckStatus.CLOSED);
            assertThat(entity.getClosedBy()).isEqualTo(USER_ID);
            assertThat(entity.getClosedAt()).isNotNull();
        }

        @Test
        @DisplayName("安否確認クローズ_既にクローズ済み_BusinessException")
        void 安否確認クローズ_既にクローズ済み_BusinessException() {
            // Given
            SafetyCheckEntity entity = createClosedCheck();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.closeSafetyCheck(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SafetyCheckErrorCode.SAFETY_CHECK_ALREADY_CLOSED));
        }

        @Test
        @DisplayName("安否確認クローズ_存在しない_BusinessException")
        void 安否確認クローズ_存在しない_BusinessException() {
            // Given
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.closeSafetyCheck(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
        }
    }

    // ========================================
    // getResults
    // ========================================

    @Nested
    @DisplayName("getResults")
    class GetResults {

        @Test
        @DisplayName("結果集計取得_正常_カウント正確")
        void 結果集計取得_正常_カウント正確() {
            // Given
            SafetyCheckEntity check = createActiveCheck();
            List<SafetyResponseEntity> responses = List.of(response(1L, SafetyResponseStatus.SAFE),
                    response(2L, SafetyResponseStatus.SAFE), response(3L, SafetyResponseStatus.NEED_SUPPORT));
            SafetyResponseResponse responseDto = new SafetyResponseResponse(
                    1L, SAFETY_CHECK_ID, 1L, "SAFE", null, null,
                    false, null, null, LocalDateTime.now());

            given(safetyCheckRepository.findById(SAFETY_CHECK_ID)).willReturn(Optional.of(check));
            given(safetyResponseRepository.findBySafetyCheckIdOrderByRespondedAtAsc(SAFETY_CHECK_ID))
                    .willReturn(responses);
            given(mapper.toSafetyResponseResponseList(responses))
                    .willReturn(List.of(responseDto));
            // 未回答は「発動時の総数 − 回答数」ではなく、未回答者一覧と同じ集合の件数
            given(audienceResolver.resolveUnrespondedUserIds(
                    SafetyCheckScopeType.TEAM, SCOPE_ID, ACTIVATED_AT, List.of(1L, 2L, 3L)))
                    .willReturn(List.of(4L, 5L));

            // When
            SafetyCheckResultsResponse result = safetyCheckService.getResults(SAFETY_CHECK_ID, USER_ID);

            // Then
            assertThat(result.getSafetyCheckId()).isEqualTo(SAFETY_CHECK_ID);
            assertThat(result.getTotalTargetCount()).isEqualTo(10);
            assertThat(result.getRespondedCount()).isEqualTo(3L);
            assertThat(result.getSafeCount()).isEqualTo(2L);
            assertThat(result.getNeedSupportCount()).isEqualTo(1L);
            assertThat(result.getOtherCount()).isZero();
            assertThat(result.getUnrespondedCount()).isEqualTo(2L);
        }

        private SafetyResponseEntity response(Long userId, SafetyResponseStatus status) {
            return SafetyResponseEntity.builder()
                    .safetyCheckId(SAFETY_CHECK_ID).userId(userId).status(status).build();
        }
    }

    // ========================================
    // getUnrespondedUsers
    // ========================================

    @Nested
    @DisplayName("getUnrespondedUsers")
    class GetUnrespondedUsers {

        @Test
        @DisplayName("未回答ユーザー一覧取得_正常_対象者のうち未回答の人だけ")
        void 未回答ユーザー一覧取得_正常_未回答の人だけ() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            given(safetyCheckRepository.findById(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));
            given(safetyResponseRepository.findRespondedUserIdsBySafetyCheckId(SAFETY_CHECK_ID))
                    .willReturn(List.of(1L, 2L));
            given(audienceResolver.resolveUnrespondedUserIds(
                    SafetyCheckScopeType.TEAM, SCOPE_ID, ACTIVATED_AT, List.of(1L, 2L)))
                    .willReturn(List.of(3L));
            UnrespondedUserResponse expected = new UnrespondedUserResponse(3L, "未回答 花子", null);
            given(profileAssembler.toUnrespondedUsers(List.of(3L))).willReturn(List.of(expected));

            // When
            List<UnrespondedUserResponse> result = safetyCheckService.getUnrespondedUsers(SAFETY_CHECK_ID, USER_ID);

            // Then
            assertThat(result).containsExactly(expected);
        }

        @Test
        @DisplayName("未回答ユーザー一覧取得_存在しない_BusinessException")
        void 未回答ユーザー一覧取得_存在しない_BusinessException() {
            // Given
            given(safetyCheckRepository.findById(SAFETY_CHECK_ID)).willReturn(Optional.empty());

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.getUnrespondedUsers(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
        }
    }

    // ========================================
    // getHistory
    // ========================================

    @Nested
    @DisplayName("getHistory")
    class GetHistory {

        @Test
        @DisplayName("履歴取得_正常_ページ返却")
        void 履歴取得_正常_ページ返却() {
            // Given
            SafetyCheckEntity entity = createClosedCheck();
            SafetyCheckResponse response = createCheckResponse();
            Page<SafetyCheckEntity> page = new PageImpl<>(List.of(entity), PageRequest.of(0, 10), 1);
            given(safetyCheckRepository.findClosedByScopeOrderByClosedAtDesc(
                    SafetyCheckScopeType.TEAM, SCOPE_ID, PageRequest.of(0, 10)))
                    .willReturn(page);
            given(mapper.toSafetyCheckResponse(entity)).willReturn(response);
            given(accessControlService.isMember(USER_ID, SCOPE_ID, "TEAM")).willReturn(true);

            // When
            Page<SafetyCheckResponse> result = safetyCheckService.getHistory("TEAM", SCOPE_ID, 0, 10, USER_ID);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }
    }

    // ========================================
    // sendReminder
    // ========================================

    @Nested
    @DisplayName("sendReminder")
    class SendReminder {

        @Test
        @DisplayName("リマインド送信_正常_lastReminderAt更新")
        void リマインド送信_正常_lastReminderAt更新() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));
            given(safetyCheckRepository.save(entity)).willReturn(entity);

            // When
            safetyCheckService.sendReminder(SAFETY_CHECK_ID, USER_ID);

            // Then
            assertThat(entity.getLastReminderAt()).isNotNull();
            verify(safetyCheckRepository).save(entity);
        }

        @Test
        @DisplayName("Issue #2834/CMP-056: 通知は業務TX内で作らず、AFTER_COMMIT用イベントをpublishするだけ")
        void リマインド送信_通知はイベントpublishに委ねられる() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));
            given(safetyCheckRepository.save(entity)).willReturn(entity);
            given(safetyResponseRepository.findRespondedUserIdsBySafetyCheckId(SAFETY_CHECK_ID))
                    .willReturn(List.of(1L));
            given(audienceResolver.resolveUnrespondedUserIds(
                    SafetyCheckScopeType.TEAM, SCOPE_ID, ACTIVATED_AT, List.of(1L)))
                    .willReturn(List.of(2L, 3L));

            // When
            safetyCheckService.sendReminder(SAFETY_CHECK_ID, USER_ID);

            // Then: 業務TX内では通知を1件も作らず、イベントだけを publish する。
            org.mockito.ArgumentCaptor<SafetyCheckNotificationEvent> captor =
                    org.mockito.ArgumentCaptor.forClass(SafetyCheckNotificationEvent.class);
            verify(eventPublisher).publishEvent(captor.capture());
            assertThat(captor.getValue().kind()).isEqualTo(SafetyCheckNotificationKind.REMINDER);
            // 宛先は未回答の対象者だけ。操作した管理者（USER_ID）は宛先ではなく操作者として載る。
            assertThat(captor.getValue().recipientUserIds()).containsExactly(2L, 3L);
            assertThat(captor.getValue().actorUserId()).isEqualTo(USER_ID);
            assertThat(captor.getValue().scopeId()).isEqualTo(entity.getScopeId());
        }

        @Test
        @DisplayName("AC-8: 未回答者が0人なら通知イベントを出さずに成功し、送信時刻は記録する")
        void リマインド送信_未回答0人_通知なしで成功() {
            SafetyCheckEntity entity = createActiveCheck();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));
            given(safetyCheckRepository.save(entity)).willReturn(entity);

            safetyCheckService.sendReminder(SAFETY_CHECK_ID, USER_ID);

            org.mockito.Mockito.verifyNoInteractions(eventPublisher);
            assertThat(entity.getLastReminderAt()).isNotNull();
        }

        @Test
        @DisplayName("AC-2の入口: 業務検証で例外になる場合、通知イベントは publish されない（=通知は作られない）")
        void リマインド送信_業務例外時はイベントがpublishされない() {
            // Given
            SafetyCheckEntity entity = createClosedCheck();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.sendReminder(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            org.mockito.Mockito.verify(eventPublisher, org.mockito.Mockito.never())
                    .publishEvent(any(SafetyCheckNotificationEvent.class));
        }

        @Test
        @DisplayName("リマインド送信_クローズ済み_BusinessException")
        void リマインド送信_クローズ済み_BusinessException() {
            // Given
            SafetyCheckEntity entity = createClosedCheck();
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.sendReminder(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SafetyCheckErrorCode.SAFETY_CHECK_ALREADY_CLOSED));
        }

        @Test
        @DisplayName("リマインド送信_間隔短すぎ_BusinessException")
        void リマインド送信_間隔短すぎ_BusinessException() {
            // Given
            SafetyCheckEntity entity = createActiveCheck();
            entity.updateLastReminderAt(); // 直前にリマインド送信済み
            given(safetyCheckRepository.findByIdForUpdate(SAFETY_CHECK_ID)).willReturn(Optional.of(entity));

            // When & Then
            assertThatThrownBy(() -> safetyCheckService.sendReminder(SAFETY_CHECK_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(SafetyCheckErrorCode.REMIND_TOO_FREQUENT));
        }

        @ParameterizedTest(name = "設定間隔 {0} 分 → 最短 {1} 分")
        @CsvSource(value = {"null, 5", "1, 5", "5, 5", "30, 30"}, nullValues = "null")
        @DisplayName("リマインドの最短間隔は5分と設定間隔の長い方。ちょうど過ぎた時刻からは送れる")
        void リマインドの最短間隔(Integer configured, int expectedMinutes) {
            LocalDateTime last = LocalDateTime.of(2026, 12, 25, 10, 0);
            SafetyCheckEntity entity = createActiveCheck().toBuilder()
                    .reminderIntervalMinutes(configured).lastReminderAt(last).build();

            assertThat(entity.isReminderTooSoon(last.plusMinutes(expectedMinutes).minusNanos(1))).isTrue();
            assertThat(entity.isReminderTooSoon(last.plusMinutes(expectedMinutes))).isFalse();
        }
    }
}
