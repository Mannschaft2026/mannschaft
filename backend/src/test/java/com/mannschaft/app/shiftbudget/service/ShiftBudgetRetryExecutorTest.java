package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ShiftBudgetRetryExecutor} の単体テスト（Issue #2990 L13 で新設）。
 *
 * <p><b>是正前は本クラスの単体テストが 1 本も存在しなかった</b>。
 * {@code ShiftBudgetFailedEventServiceTest} も {@code ShiftBudgetRetryBatchJobTest} も
 * {@code ShiftBudgetRetryExecutor} をモックで差し替えており、リトライ 3 種の分岐も
 * 通知の再送経路も一度も実行されていなかった。L13 の欠陥
 * （通知の失敗が着手マーク・FAILED 化を巻き戻す）が長く見えていなかった一因である。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ShiftBudgetRetryExecutor 単体テスト")
class ShiftBudgetRetryExecutorTest {

    private static final Long ALLOCATION_ID = 42L;

    @Mock
    private ShiftBudgetFailedEventRepository repository;
    @Mock
    private ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    @Mock
    private ShiftBudgetNotificationResendService notificationResendService;
    /** TransactionTemplate の入口（モックの TX マネージャは何もしない）。 */
    @Mock
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private ShiftBudgetRetryExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new ShiftBudgetRetryExecutor(
                repository, thresholdAlertEvaluationService, notificationResendService,
                new ObjectMapper(), transactionManager);
    }

    private ShiftBudgetFailedEventEntity entity(ShiftBudgetFailedEventType type,
                                                Long sourceId, String payload) {
        ShiftBudgetFailedEventEntity row = ShiftBudgetFailedEventEntity.builder()
                .id(1L)
                .organizationId(1L)
                .eventType(type)
                .sourceId(sourceId)
                .payload(payload)
                .retryCount(0)
                .status(ShiftBudgetFailedEventStatus.PENDING)
                .build();
        given(repository.findForUpdate(row.getId(), row.getOrganizationId())).willReturn(Optional.of(row));
        return row;
    }

    @Test
    @DisplayName("NOTIFICATION_SEND 成功 → 再送サービスへ payload を渡し SUCCEEDED になる")
    void 通知再送成功() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID,
                "{\"user_ids\":[10,11],\"type\":\"SHIFT_BUDGET_THRESHOLD_ALERT\",\"title\":\"t\","
                        + "\"body\":\"b\",\"title_key\":\"k.title\",\"body_key\":\"k.body80\","
                        + "\"threshold_percent\":80,"
                        + "\"source_type\":\"SHIFT_BUDGET_ALLOCATION\","
                        + "\"source_id\":42,\"scope_id\":1,\"action_url\":\"/u\"}");

        boolean result = executor.execute(e);

        assertThat(result).isTrue();
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.SUCCEEDED);
        // Issue #2908: 保存済みの ja 固定文字列ではなく i18n キーと閾値を渡すこと。
        verify(notificationResendService).resend(
                eq(List.of(10L, 11L)), eq("SHIFT_BUDGET_THRESHOLD_ALERT"),
                eq("k.title"), eq("k.body80"), eq(80),
                eq("t"), eq("b"),
                eq("SHIFT_BUDGET_ALLOCATION"), eq(42L), eq(1L), eq("/u"));
    }

    @Test
    @DisplayName("NOTIFICATION_SEND 失敗 → FAILED として記録し retry_count が積み上がる（rollback で消えない）")
    void 通知再送失敗でも記録が残る() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID,
                "{\"user_ids\":[10],\"title\":\"t\",\"body\":\"b\",\"title_key\":\"k.title\","
                        + "\"body_key\":\"k.body80\",\"threshold_percent\":80,"
                        + "\"source_id\":42,\"scope_id\":1}");
        willThrow(new IllegalStateException("Notification resend failed for 1/1 recipients: [10]"))
                .given(notificationResendService).resend(
                        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        boolean result = executor.execute(e);

        assertThat(result).isFalse();
        assertThat(e.getRetryCount()).isEqualTo(1);
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.PENDING);
        assertThat(e.getErrorMessage()).contains("Notification resend failed");
        // 着手マーク（saveAndFlush）と結果記録（save）の両方が呼ばれていること。
        verify(repository, times(1)).saveAndFlush(e);
        verify(repository, times(1)).save(e);
    }

    @Test
    @DisplayName("部分失敗では同じpayloadのuser_idsだけ未成功者へ縮める")
    void 部分失敗で未成功受信者だけを保持する() throws Exception {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID,
                "{\"user_ids\":[10,11],\"title\":\"t\",\"unknown_field\":\"preserved\"}");
        willThrow(new ShiftBudgetNotificationResendService.FailedRecipientsException(List.of(11L), 2))
                .given(notificationResendService).resend(
                        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        boolean result = executor.execute(e);

        assertThat(result).isFalse();
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.PENDING);
        assertThat(e.getRetryCount()).isEqualTo(1);
        ObjectMapper mapper = new ObjectMapper();
        var payload = mapper.readTree(e.getPayload());
        assertThat(mapper.convertValue(payload.path("user_ids"), new TypeReference<List<Long>>() { }))
                .containsExactly(11L);
        assertThat(payload.path("title").asText()).isEqualTo("t");
        assertThat(payload.path("unknown_field").asText()).isEqualTo("preserved");
        verify(repository).save(e);
    }

    @Test
    @DisplayName("部分失敗IDが元payloadに無ければpayloadを変えず失敗を記録する")
    void payloadと一致しない失敗IDでは進捗を更新しない() throws Exception {
        String originalPayload = "{\"user_ids\":[10,11],\"unknown_field\":\"preserved\"}";
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID, originalPayload);
        willThrow(new ShiftBudgetNotificationResendService.FailedRecipientsException(List.of(12L), 2))
                .given(notificationResendService).resend(
                        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        boolean result = executor.execute(e);

        assertThat(result).isFalse();
        assertThat(e.getPayload()).isEqualTo(originalPayload);
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.PENDING);
        assertThat(e.getRetryCount()).isEqualTo(1);
        assertThat(e.getErrorMessage()).contains("Failed recipient IDs are not present in payload user_ids");
        verify(repository).save(e);
    }

    @Test
    @DisplayName("NOTIFICATION_SEND payload に user_ids が無い → 再送を呼ばず FAILED（空・0件の攻め口）")
    void 通知再送_受信者なしペイロード() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID, "{\"user_ids\":[]}");

        assertThat(executor.execute(e)).isFalse();
        assertThat(e.getErrorMessage()).contains("no user_ids");
        verifyNoInteractions(notificationResendService);
    }

    @Test
    @DisplayName("P1-b: 旧 payload（i18n キー無し）でも threshold_percent からキーを導出して再送に成功する")
    void 通知再送_旧payloadを救う() {
        // Issue #2908 より前に永続化された行にはこの2キーが無い。必須にすると
        // アップグレードを境に未送信の通知がまとめて EXHAUSTED になって失われる。
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID,
                "{\"user_ids\":[10],\"type\":\"SHIFT_BUDGET_THRESHOLD_ALERT\","
                        + "\"title\":\"シフト予算 警告 (120%)\",\"body\":\"予算 120% を超過しました（重大）\","
                        + "\"source_type\":\"SHIFT_BUDGET_ALLOCATION\",\"source_id\":42,"
                        + "\"scope_id\":1,\"action_url\":\"/u\",\"threshold_percent\":120}");

        boolean result = executor.execute(e);

        assertThat(result)
                .as("旧形式 payload の再送が失敗すると、未送信の通知がリトライ上限で失われる")
                .isTrue();
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.SUCCEEDED);
        verify(notificationResendService).resend(
                eq(List.of(10L)), eq("SHIFT_BUDGET_THRESHOLD_ALERT"),
                eq("notification.shiftBudget.thresholdAlert.title"),
                eq("notification.shiftBudget.thresholdAlert.body120"),
                eq(120),
                eq("シフト予算 警告 (120%)"), eq("予算 120% を超過しました（重大）"),
                eq("SHIFT_BUDGET_ALLOCATION"), eq(42L), eq(1L), eq("/u"));
    }

    @Test
    @DisplayName("P1-b: threshold_percent すら無い最古の payload でも、保存済みの固定文言で再送する")
    void 通知再送_閾値も無い最古payload() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.NOTIFICATION_SEND, ALLOCATION_ID,
                "{\"user_ids\":[10],\"title\":\"保存済み件名\",\"body\":\"保存済み本文\"}");

        assertThat(executor.execute(e))
                .as("i18n キーも閾値も無い行を捨てない（ja で届けるほうが失うよりよい）")
                .isTrue();
        verify(notificationResendService).resend(
                eq(List.of(10L)), any(), eq(null), eq(null), eq(null),
                eq("保存済み件名"), eq("保存済み本文"), any(), any(), any(), any());
    }

    @Test
    @DisplayName("THRESHOLD_ALERT → TX の外で整合させた判定の副作用を実行し SUCCEEDED になる（CMP-260909-2152 r3 P1-A／r8 P1）")
    void 閾値再評価() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.THRESHOLD_ALERT, ALLOCATION_ID, "{}");
        ThresholdAlertEvaluationService.Decision decision = new ThresholdAlertEvaluationService.Decision(
                ALLOCATION_ID, new java.math.BigDecimal("80000"), List.of(80));
        given(thresholdAlertEvaluationService.consistentDecision(ALLOCATION_ID)).willReturn(decision);

        assertThat(executor.execute(e)).isTrue();
        verify(thresholdAlertEvaluationService).fireDecision(decision);
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.SUCCEEDED);
    }

    @Test
    @DisplayName("試練75b THRESHOLD_ALERT の再試行で、判定中に訂正が続いて整合した値を得られなければ副作用を起こさず FAILED（Codex r8 P1）")
    void 閾値再評価_整合した値を得られない() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.THRESHOLD_ALERT, ALLOCATION_ID, "{}");
        given(thresholdAlertEvaluationService.consistentDecision(ALLOCATION_ID))
                .willThrow(new IllegalStateException("閾値判定中に訂正が続いた"));

        assertThat(executor.execute(e)).isFalse();
        verify(thresholdAlertEvaluationService, org.mockito.Mockito.never()).fireDecision(any());
        assertThat(e.getErrorMessage()).contains("訂正が続いた");
    }

    @Test
    @DisplayName("THRESHOLD_ALERT で source_id が null → FAILED（null の攻め口）")
    void 閾値再評価_sourceIdなし() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.THRESHOLD_ALERT, null, "{}");

        assertThat(executor.execute(e)).isFalse();
        assertThat(e.getErrorMessage()).contains("no source_id");
        verifyNoInteractions(thresholdAlertEvaluationService);
    }

    @Test
    @DisplayName("WORKFLOW_START → payload の allocation_id で閾値再評価へ委譲する")
    void ワークフロー再開始() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.WORKFLOW_START, 900L, "{\"allocation_id\":42}");

        ThresholdAlertEvaluationService.Decision decision = new ThresholdAlertEvaluationService.Decision(
                ALLOCATION_ID, new java.math.BigDecimal("150000"), List.of(80, 100, 120));
        given(thresholdAlertEvaluationService.consistentDecision(ALLOCATION_ID)).willReturn(decision);

        assertThat(executor.execute(e)).isTrue();
        verify(thresholdAlertEvaluationService).fireDecision(decision);
    }

    @Test
    @DisplayName("MAX_RETRY 到達で EXHAUSTED（境界値の攻め口）")
    void 上限到達でEXHAUSTED() {
        ShiftBudgetFailedEventEntity e = ShiftBudgetFailedEventEntity.builder()
                .id(1L)
                .organizationId(1L)
                .eventType(ShiftBudgetFailedEventType.THRESHOLD_ALERT)
                .sourceId(null)
                .payload("{}")
                .retryCount(ShiftBudgetRetryExecutor.MAX_RETRY - 1)
                .status(ShiftBudgetFailedEventStatus.PENDING)
                .build();
        given(repository.findForUpdate(e.getId(), e.getOrganizationId())).willReturn(Optional.of(e));

        assertThat(executor.execute(e)).isFalse();
        assertThat(e.getRetryCount()).isEqualTo(ShiftBudgetRetryExecutor.MAX_RETRY);
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.EXHAUSTED);
        assertThat(executor.isTerminal(e.getStatus())).isTrue();
    }

    @Test
    @DisplayName("CONSUMPTION_RECORD は自動再実行せず即 EXHAUSTED（手動補正運用）")
    void 消化記録は手動補正運用() {
        ShiftBudgetFailedEventEntity e = entity(
                ShiftBudgetFailedEventType.CONSUMPTION_RECORD, 7L, "{}");

        assertThat(executor.retireBatchCandidate(e)).isTrue();
        assertThat(e.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.EXHAUSTED);
        verifyNoInteractions(thresholdAlertEvaluationService);
        verifyNoInteractions(notificationResendService);
    }

    @Test
    void 自動上限に達した最新行は試行情報を変えず退避する() {
        LocalDateTime previous = LocalDateTime.of(2026, 1, 1, 0, 0);
        ShiftBudgetFailedEventEntity row = ShiftBudgetFailedEventEntity.builder()
                .id(1L).organizationId(1L).eventType(ShiftBudgetFailedEventType.THRESHOLD_ALERT)
                .retryCount(ShiftBudgetRetryExecutor.MAX_RETRY).status(ShiftBudgetFailedEventStatus.PENDING)
                .lastRetriedAt(previous).errorMessage("初回診断").build();
        given(repository.findForUpdate(1L, 1L)).willReturn(Optional.of(row));

        assertThat(executor.retireBatchCandidate(row)).isTrue();
        assertThat(row.getStatus()).isEqualTo(ShiftBudgetFailedEventStatus.EXHAUSTED);
        assertThat(row.getRetryCount()).isEqualTo(ShiftBudgetRetryExecutor.MAX_RETRY);
        assertThat(row.getLastRetriedAt()).isEqualTo(previous);
        assertThat(row.getErrorMessage()).isEqualTo("初回診断");
        verify(repository).save(row);
        verifyNoInteractions(thresholdAlertEvaluationService, notificationResendService);
    }

    @Test
    void 最新行が別の世代なら上限候補の退避で上書きしない() {
        ShiftBudgetFailedEventEntity latest = ShiftBudgetFailedEventEntity.builder()
                .id(1L).organizationId(1L).eventType(ShiftBudgetFailedEventType.THRESHOLD_ALERT)
                .retryCount(4).status(ShiftBudgetFailedEventStatus.EXHAUSTED).build();
        ShiftBudgetFailedEventEntity candidate = latest.toBuilder()
                .retryCount(3).status(ShiftBudgetFailedEventStatus.PENDING).build();
        given(repository.findForUpdate(1L, 1L)).willReturn(Optional.of(latest));

        assertThat(executor.retireBatchCandidate(candidate)).isFalse();
        assertThat(latest.getRetryCount()).isEqualTo(4);
        verify(repository, org.mockito.Mockito.never()).save(any());
        verifyNoInteractions(thresholdAlertEvaluationService, notificationResendService);
    }
}
