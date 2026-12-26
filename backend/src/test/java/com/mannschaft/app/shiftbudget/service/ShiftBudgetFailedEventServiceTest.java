package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.FailedEventResponse;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link ShiftBudgetFailedEventService} 単体テスト（Phase 10-β）。
 *
 * <p>カバレッジ:</p>
 * <ul>
 *   <li>recordFailure: PENDING で永続化される</li>
 *   <li>claim（CMP-260909-2152 β2）: 着手・終端 409・リース・別組織 404・世代違い 409</li>
 *   <li>recordResult: 条件付き記録（初回診断の保持・古い試行の破棄）</li>
 *   <li>requireBudgetAdmin（手動再試行の認可）: BUDGET_ADMIN なし → 403</li>
 *   <li>markManualResolved: ステータス遷移 + 監査ログ</li>
 *   <li>list: status 絞り込み有 / 無</li>
 *   <li>list: BUDGET_VIEW 権限なし → 403</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftBudgetFailedEventService 単体テスト")
class ShiftBudgetFailedEventServiceTest {

    private static final Long ORG_ID = 1L;
    private static final Long OTHER_ORG_ID = 99L;
    private static final Long EVENT_ID = 50L;
    private static final Long USER_ID = 100L;

    @Mock
    private ShiftBudgetFailedEventRepository repository;
    @Mock
    private ShiftBudgetFeatureService featureService;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private AuditLogService auditLogService;
    /** 業務壁時計（JST）を固定する。リース判定の基準。 */
    private static final java.time.Clock CLOCK = java.time.Clock.fixed(
            java.time.Instant.parse("2026-06-15T03:00:00Z"), java.time.ZoneId.of("Asia/Tokyo"));
    private static final java.time.LocalDateTime NOW = java.time.LocalDateTime.now(CLOCK);

    private ShiftBudgetFailedEventService service;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ShiftBudgetFailedEventType.class,
            names = {"CONSUMPTION_RECORD", "CONSUMPTION_CANCEL"})
    @org.junit.jupiter.params.provider.NullSource
    void 非対応または不明種別は着手前に拒否し全フィールドを保持する(ShiftBudgetFailedEventType type) {
        ShiftBudgetFailedEventEntity entity = sample(ShiftBudgetFailedEventStatus.PENDING)
                .toBuilder().eventType(type).id(EVENT_ID)
                .updatedAt(java.time.LocalDateTime.of(2026, 1, 1, 0, 0)).build();
        ShiftBudgetFailedEventEntity before = entity.toBuilder().build();
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(entity));

        assertThatThrownBy(() -> service.claimForManualRetry(ORG_ID, EVENT_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE));

        assertThat(entity).usingRecursiveComparison().isEqualTo(before);
        verify(repository, never()).saveAndFlush(any());
        verify(repository, never()).save(any());
    }

    @BeforeEach
    void setUp() {
        service = new ShiftBudgetFailedEventService(
                repository, featureService, accessControlService,
                new com.mannschaft.app.common.ScopeContentAccessGate(accessControlService, teamIds -> java.util.Set.of()),
                auditLogService, new ObjectMapper(), CLOCK);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private ShiftBudgetFailedEventEntity sample(ShiftBudgetFailedEventStatus status) {
        return ShiftBudgetFailedEventEntity.builder()
                .organizationId(ORG_ID)
                .eventType(ShiftBudgetFailedEventType.THRESHOLD_ALERT)
                .sourceId(42L)
                .payload("{}")
                .errorMessage("Test error")
                .retryCount(0)
                .status(status)
                .build();
    }

    @Test
    @DisplayName("recordFailure: PENDING で永続化される")
    void recordFailure_正常系() {
        given(repository.save(any(ShiftBudgetFailedEventEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));

        ShiftBudgetFailedEventEntity result = service.recordFailure(
                ORG_ID,
                ShiftBudgetFailedEventType.THRESHOLD_ALERT,
                42L,
                Map.of("allocation_id", 42L),
                "RuntimeException: test");

        assertThat(result.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.PENDING);
        assertThat(result.getRetryCount()).isZero();
        assertThat(result.getOrganizationId()).isEqualTo(ORG_ID);
        assertThat(result.getEventType()).isEqualTo(ShiftBudgetFailedEventType.THRESHOLD_ALERT);
        assertThat(result.getPayload()).contains("allocation_id");
    }

    @Test
    @DisplayName("claimForManualRetry: PENDING を RETRYING＋retry_count++ にして試行番号を返す")
    void claim_正常系() {
        ShiftBudgetFailedEventEntity entity = sample(ShiftBudgetFailedEventStatus.PENDING).toBuilder().id(EVENT_ID).build();
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(entity));
        given(repository.saveAndFlush(any())).willAnswer(inv -> inv.getArgument(0));

        ShiftBudgetRetryClaim claim = service.claimForManualRetry(ORG_ID, EVENT_ID);

        assertThat(claim.attempt()).isEqualTo(1);
        assertThat(claim.failedEventId()).isEqualTo(EVENT_ID);
        assertThat(entity.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.RETRYING);
        assertThat(entity.getRetryCount()).isEqualTo(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ShiftBudgetFailedEventStatus.class,
            names = {"SUCCEEDED", "MANUAL_RESOLVED"})
    @DisplayName("claimForManualRetry: 終端ステータス → FAILED_EVENT_NOT_RETRIABLE (409)・行は変えない")
    void claim_終端は再実行不可(ShiftBudgetFailedEventStatus status) {
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(sample(status)));

        assertThatThrownBy(() -> service.claimForManualRetry(ORG_ID, EVENT_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE));
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("claimForManualRetry: EXHAUSTED は運用判断で再実行可能")
    void claim_EXHAUSTEDは再実行可能() {
        ShiftBudgetFailedEventEntity entity = sample(ShiftBudgetFailedEventStatus.EXHAUSTED).toBuilder().retryCount(3).build();
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(entity));
        given(repository.saveAndFlush(any())).willAnswer(inv -> inv.getArgument(0));

        assertThat(service.claimForManualRetry(ORG_ID, EVENT_ID).attempt()).isEqualTo(4);
    }

    @Test
    @DisplayName("claimForManualRetry: RETRYING でリース内（実行中）→ 409、リース切れなら再着手できる")
    void claim_リース() {
        ShiftBudgetFailedEventEntity running = sample(ShiftBudgetFailedEventStatus.RETRYING).toBuilder()
                .retryCount(1).lastRetriedAt(NOW.minusMinutes(9)).build();
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(running));
        assertThatThrownBy(() -> service.claimForManualRetry(ORG_ID, EVENT_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE));

        ShiftBudgetFailedEventEntity abandoned = sample(ShiftBudgetFailedEventStatus.RETRYING).toBuilder()
                .retryCount(1).lastRetriedAt(NOW.minusMinutes(11)).build();
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(abandoned));
        given(repository.saveAndFlush(any())).willAnswer(inv -> inv.getArgument(0));
        assertThat(service.claimForManualRetry(ORG_ID, EVENT_ID).attempt()).isEqualTo(2);
    }

    @Test
    @DisplayName("claimForManualRetry: 別組織・不在の event ID → FAILED_EVENT_NOT_FOUND (IDOR 対策で 404)")
    void claim_別組織は404() {
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.claimForManualRetry(ORG_ID, EVENT_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));
    }

    @Test
    @DisplayName("claimIfUnchanged: 取得時から世代が進んでいれば 409 で行は変えない")
    void claimIfUnchanged_世代違いは409() {
        ShiftBudgetFailedEventEntity entity = sample(ShiftBudgetFailedEventStatus.PENDING).toBuilder()
                .retryCount(1).lastRetriedAt(NOW.minusMinutes(30)).build();
        given(repository.findByIdForUpdate(EVENT_ID)).willReturn(Optional.of(entity));

        assertThatThrownBy(() -> service.claimIfUnchanged(EVENT_ID, ShiftBudgetFailedEventStatus.PENDING, 0, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE));
        assertThat(entity.getRetryCount()).isEqualTo(1);
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("recordResult: RETRYING かつ試行番号一致なら記録し、失敗でも初回診断を保持する")
    void recordResult_一致すれば記録() {
        ShiftBudgetFailedEventEntity entity = sample(ShiftBudgetFailedEventStatus.RETRYING).toBuilder().retryCount(1).build();
        given(repository.findByIdForUpdate(EVENT_ID)).willReturn(Optional.of(entity));

        assertThat(service.recordResult(EVENT_ID, 1, false, "IllegalStateException: 今回の失敗", null)).isTrue();

        assertThat(entity.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.PENDING);
        assertThat(entity.getErrorMessage()).isEqualTo("Test error");
        verify(repository).save(entity);
    }

    @Test
    @DisplayName("recordResult: 試行番号が古い・手動補正済みなら 0 件扱いで捨てる")
    void recordResult_不一致は破棄() {
        ShiftBudgetFailedEventEntity newer = sample(ShiftBudgetFailedEventStatus.RETRYING).toBuilder().retryCount(2).build();
        given(repository.findByIdForUpdate(EVENT_ID)).willReturn(Optional.of(newer));
        assertThat(service.recordResult(EVENT_ID, 1, true, null, null)).isFalse();
        assertThat(newer.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.RETRYING);

        ShiftBudgetFailedEventEntity resolved = sample(ShiftBudgetFailedEventStatus.MANUAL_RESOLVED).toBuilder().retryCount(1).build();
        given(repository.findByIdForUpdate(EVENT_ID)).willReturn(Optional.of(resolved));
        assertThat(service.recordResult(EVENT_ID, 1, false, "x", null)).isFalse();
        assertThat(resolved.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.MANUAL_RESOLVED);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("requireBudgetAdmin（手動再試行の認可）: BUDGET_ADMIN 権限なし → BUDGET_ADMIN_REQUIRED (403)")
    void retry権限なし() {
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.hasPermission(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(ORG_ID), org.mockito.ArgumentMatchers.eq("ORGANIZATION"), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        given(accessControlService.hasPermission(USER_ID, ORG_ID, "ORGANIZATION", "BUDGET_ADMIN")).willReturn(false);

        assertThatThrownBy(() -> service.requireBudgetAdmin(ORG_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED));
    }

    @Test
    @DisplayName("markManualResolved: MANUAL_RESOLVED へ遷移 + 監査ログ FAILED_EVENT_RESOLVED")
    void markManualResolved_正常系() {
        ShiftBudgetFailedEventEntity entity = sample(ShiftBudgetFailedEventStatus.EXHAUSTED);
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.hasPermission(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(ORG_ID), org.mockito.ArgumentMatchers.eq("ORGANIZATION"), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        given(repository.findForUpdate(EVENT_ID, ORG_ID)).willReturn(Optional.of(entity));
        given(repository.save(any())).willAnswer(inv -> inv.getArgument(0));

        FailedEventResponse result = service.markManualResolved(ORG_ID, EVENT_ID);

        assertThat(result.status()).isEqualTo(ShiftBudgetFailedEventStatus.MANUAL_RESOLVED.name());
        verify(auditLogService).record(eq("FAILED_EVENT_RESOLVED"), eq(USER_ID),
                any(), any(), eq(ORG_ID), any(), any(), any(), any());
    }

    @Test
    @DisplayName("list: status=null で全件取得 + BUDGET_VIEW 権限チェック")
    void list_status未指定で全件() {
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.hasPermission(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(ORG_ID), org.mockito.ArgumentMatchers.eq("ORGANIZATION"), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        given(repository.findByOrganizationId(eq(ORG_ID), any(Pageable.class)))
                .willReturn(List.of(sample(ShiftBudgetFailedEventStatus.PENDING),
                        sample(ShiftBudgetFailedEventStatus.EXHAUSTED)));

        List<FailedEventResponse> result = service.list(ORG_ID, null, 0, 20);

        assertThat(result).hasSize(2);
        verify(repository, times(1)).findByOrganizationId(eq(ORG_ID), any(Pageable.class));
        verify(repository, never()).findByOrganizationIdAndStatus(any(), any(), any());
    }

    @Test
    @DisplayName("list: status 指定で絞り込み取得")
    void list_status指定() {
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.hasPermission(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(ORG_ID), org.mockito.ArgumentMatchers.eq("ORGANIZATION"), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        given(repository.findByOrganizationIdAndStatus(eq(ORG_ID),
                eq(ShiftBudgetFailedEventStatus.EXHAUSTED), any(Pageable.class)))
                .willReturn(List.of(sample(ShiftBudgetFailedEventStatus.EXHAUSTED)));

        List<FailedEventResponse> result = service.list(
                ORG_ID, ShiftBudgetFailedEventStatus.EXHAUSTED, 0, 20);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).status()).isEqualTo("EXHAUSTED");
    }

    @Test
    @DisplayName("list: BUDGET_VIEW 権限なし → BUDGET_VIEW_REQUIRED (403)")
    void list_権限なし() {
        given(accessControlService.isSystemAdmin(USER_ID)).willReturn(false);
        given(accessControlService.isMember(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.hasPermission(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(ORG_ID), org.mockito.ArgumentMatchers.eq("ORGANIZATION"), org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        given(accessControlService.hasPermission(USER_ID, ORG_ID, "ORGANIZATION", "BUDGET_VIEW")).willReturn(false);

        assertThatThrownBy(() -> service.list(ORG_ID, null, 0, 20))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode())
                        .isEqualTo(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED.getCode()));
    }

    @Test
    @DisplayName("recordFailure: error_message 4000 文字超は切り詰め")
    void recordFailure_長すぎるエラーメッセージは切詰め() {
        given(repository.save(any(ShiftBudgetFailedEventEntity.class)))
                .willAnswer(inv -> inv.getArgument(0));

        String longMsg = "x".repeat(5000);
        ArgumentCaptor<ShiftBudgetFailedEventEntity> cap =
                ArgumentCaptor.forClass(ShiftBudgetFailedEventEntity.class);
        service.recordFailure(ORG_ID, ShiftBudgetFailedEventType.THRESHOLD_ALERT, 1L,
                Map.of(), longMsg);

        verify(repository).save(cap.capture());
        assertThat(cap.getValue().getErrorMessage()).hasSize(4000);
    }
}
