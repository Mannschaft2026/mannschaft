package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.service.PaymentRequestPaymentWebhookService;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * F22.1 統一決済 P2-c 第二波: {@link EscrowWebhookService#handleChargeRefunded}（{@code charge.refunded}）単体テスト。
 *
 * <p>test-first。Stripe 実通信は {@link StripePaymentProvider} モックで遮断する。
 * 検証: 全額返金→refunds SUCCEEDED＋escrow REFUNDED 確定 / 部分返金→PARTIALLY_REFUNDED /
 * 二重 event は 1 回（event_id 冪等）/ 既処理（SUCCEEDED 済み）は no-op / 対象なし escrow は委譲元へ
 * フォールバック可能なよう {@code false} を返す。escrow 行ロックで二重処理を防ぐ。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EscrowWebhookService.handleChargeRefunded 単体テスト（charge.refunded）")
class EscrowWebhookServiceRefundTest {

    @Mock private StripePaymentProvider stripePaymentProvider;
    @Mock private WebhookIdempotencyService idempotencyService;
    @Mock private EscrowTransactionRepository escrowTransactionRepository;
    @Mock private LedgerEntryRepository ledgerEntryRepository;
    @Mock private RefundRepository refundRepository;
    @Mock private EscrowRefundAttemptRepository refundAttempts;
    @Mock private ConnectAccountRepository connectAccounts;
    @Mock private PaymentRequestPaymentWebhookService paymentRequestPaymentWebhookService;

    @InjectMocks private EscrowWebhookService service;

    private static final UUID ESCROW_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000dd");

    private StripePaymentProvider.EscrowWebhookEventInfo refundEvent(String eventId, String refundId,
                                                                     long refundedMinor, long chargeMinor) {
        return new StripePaymentProvider.EscrowWebhookEventInfo(
                eventId, "charge.refunded", false, "pi_abc", null, refundId, refundedMinor, chargeMinor,
                java.util.Map.of());
    }

    private EscrowTransactionEntity escrow(EscrowStatus status) {
        EscrowTransactionEntity e = EscrowTransactionEntity.builder()
                .sourceKind(EscrowSourceKind.RECRUITMENT).sourceId(100L).sourceParticipantId(200L)
                .captureMode(EscrowCaptureMode.MANUAL)
                .payerScopeKind(ScopeKind.USER).payerScopeId(999L)
                .payeeKind(ScopeKind.TEAM).payeeConnectAccountId(UUID.randomUUID())
                .faceAmount(10_000L).amount(10_250L).applicationFeeAmount(500L)
                .currency("JPY").status(status).stripePaymentIntentId("pi_abc")
                .build();
        e.setId(ESCROW_ID);
        return e;
    }

    private RefundEntity pendingRefund(String stripeRefundId, long amount) {
        return RefundEntity.builder().escrowTransactionId(ESCROW_ID).stripeRefundId(stripeRefundId)
                .amount(amount).currency("JPY").reason("cancellation").status(RefundStatus.PENDING).build();
    }

    @Test
    @DisplayName("charge.refunded（全額・支払者負担モデル）→ refunds SUCCEEDED 確定・累計=transferAmount(9,750) で escrow REFUNDED 確定（true 返却・PROCESSED）")
    void fullRefund_confirmsSucceededAndRefunded() {
        // 支払者負担モデル: 全額返金の refunds.amount は transferAmount = amount(10,250) − fee(500) = 9,750。
        given(stripePaymentProvider.constructEscrowEvent(any(), any()))
                .willReturn(refundEvent("evt_r1", "re_1", 9_750L, 10_250L));
        // 存在判定（非ロック）→ escrow あり → 冪等ゲート消費。
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        given(idempotencyService.tryBegin("evt_r1", "charge.refunded", false)).willReturn(true);
        // 行ロックで escrow を取得（二重処理防止）。
        given(escrowTransactionRepository.findByStripePaymentIntentIdForUpdate("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        // 同一インスタンスを両 finder が返すことで、SUCCEEDED 確定後の累計集計に反映される（実 DB 同等）。
        RefundEntity target = pendingRefund("re_1", 9_750L);
        given(refundRepository.findByStripeRefundId("re_1")).willReturn(Optional.of(target));
        given(refundRepository.findByEscrowTransactionId(ESCROW_ID)).willReturn(List.of(target));
        given(refundRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        given(escrowTransactionRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        boolean handled = service.handleChargeRefunded("payload", "sig");

        assertThat(handled).isTrue();
        ArgumentCaptor<RefundEntity> refundCaptor = ArgumentCaptor.forClass(RefundEntity.class);
        verify(refundRepository).save(refundCaptor.capture());
        assertThat(refundCaptor.getValue().getStatus()).isEqualTo(RefundStatus.SUCCEEDED);

        ArgumentCaptor<EscrowTransactionEntity> escrowCaptor = ArgumentCaptor.forClass(EscrowTransactionEntity.class);
        verify(escrowTransactionRepository).save(escrowCaptor.capture());
        assertThat(escrowCaptor.getValue().getStatus()).isEqualTo(EscrowStatus.REFUNDED);
        verify(idempotencyService).markProcessed("evt_r1", WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("charge.refunded（部分）→ refunds SUCCEEDED・escrow PARTIALLY_REFUNDED（累計<face_amount）")
    void partialRefund_partiallyRefunded() {
        given(stripePaymentProvider.constructEscrowEvent(any(), any()))
                .willReturn(refundEvent("evt_r2", "re_2", 3_000L, 10_250L));
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        given(idempotencyService.tryBegin("evt_r2", "charge.refunded", false)).willReturn(true);
        given(escrowTransactionRepository.findByStripePaymentIntentIdForUpdate("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        given(refundRepository.findByStripeRefundId("re_2")).willReturn(Optional.of(pendingRefund("re_2", 3_000L)));
        given(refundRepository.findByEscrowTransactionId(ESCROW_ID))
                .willReturn(List.of(pendingRefund("re_2", 3_000L)));
        given(refundRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        given(escrowTransactionRepository.save(any())).willAnswer(inv -> inv.getArgument(0));

        boolean handled = service.handleChargeRefunded("payload", "sig");

        assertThat(handled).isTrue();
        ArgumentCaptor<EscrowTransactionEntity> escrowCaptor = ArgumentCaptor.forClass(EscrowTransactionEntity.class);
        verify(escrowTransactionRepository).save(escrowCaptor.capture());
        assertThat(escrowCaptor.getValue().getStatus()).isEqualTo(EscrowStatus.PARTIALLY_REFUNDED);
    }

    @Test
    void 承認付き返金は累計額と個別IDだけでは成功にしない() {
        var event = refundEvent("evt_approved", "re_approved", 3_000L, 10_250L);
        var target = approvedRefund(ESCROW_ID);
        givenRefundEvent(event, target);

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        assertThat(target.getStatus()).isEqualTo(RefundStatus.PENDING);
        verify(refundRepository, never()).save(any());
        verify(escrowTransactionRepository, never()).save(any());
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.IGNORED);
    }

    @Test
    void 個別返金はロックした対象エスクローと一致する場合だけ更新する() {
        var event = approvedRefundEvent("evt_other");
        var refund = approvedRefund(UUID.randomUUID());
        givenRefundEvent(event, refund);

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING);
        verify(refundRepository, never()).save(any());
        verify(escrowTransactionRepository, never()).save(any());
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.IGNORED);
    }

    @Test
    void 同じエスクローに属する成功証拠で承認付き返金を確定する() {
        var event = approvedRefundEvent("evt_confirmed");
        var refund = approvedRefund(ESCROW_ID);
        givenRefundEvent(event, refund);
        given(refundRepository.findByEscrowTransactionId(ESCROW_ID)).willReturn(List.of(refund));

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(refundRepository).save(refund);
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.PROCESSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"acct_original", "acct_other"})
    void 個別Refundを含まない署名イベントは保存済み参照とStripeの証拠から確定する(String destination) {
        var refund = approvedRefund(ESCROW_ID);
        var attempt = recordedPayerAttempt(refund);
        var event = refundEvent("evt_without_refunds", null, 3_000L, 10_250L);
        givenIncompleteChargeEvent(event, refund, attempt);
        given(stripePaymentProvider.retrieveEscrowRefund("re_approved")).willReturn(
                stripeRefundEvidence(attempt, "ch_original"));
        given(stripePaymentProvider.retrieveRefundableCharge("pi_abc")).willReturn(
                new StripePaymentProvider.RefundableCharge("pi_abc", "ch_original", 10_250L, 3_000L, "jpy", "tr_original"));
        given(stripePaymentProvider.retrieveEscrowReversal("tr_original", "trr_original")).willReturn(
                new StripePaymentProvider.EscrowReversalDetails("trr_original", "tr_original", 3_000L, "jpy",
                        EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt)));
        given(stripePaymentProvider.retrieveTransferDestination("tr_original")).willReturn(destination);

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        if ("acct_original".equals(destination)) {
            assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
            verify(refundRepository).save(refund);
            verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.PROCESSED);
        } else {
            assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING);
            verify(refundRepository, never()).save(any());
            verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.IGNORED);
        }
    }

    @Test
    void 受取者負担の個別返金とそれに紐づく元送金の巻戻しを確認して確定する() {
        var refund = approvedRefund(ESCROW_ID);
        var attempt = recordedPayeeAttempt(refund);
        var event = refundEvent("evt_payee_succeeded", null, 3_160L, 10_250L);
        givenIncompleteChargeEvent(event, refund, attempt);
        given(stripePaymentProvider.retrieveEscrowRefund("re_approved")).willReturn(
                payeeRefundEvidence(attempt, 3_160L, "trr_linked", EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt)));
        given(stripePaymentProvider.retrieveEscrowReversal("tr_original", "trr_linked")).willReturn(
                new StripePaymentProvider.EscrowReversalDetails("trr_linked", "tr_original", 3_160L, "jpy",
                        java.util.Map.of(), "re_approved"));
        given(stripePaymentProvider.retrieveTransferDestination("tr_original")).willReturn("acct_original");

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(refundRepository).save(refund);
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.PROCESSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"different_attempt", "missing_reversal", "different_gross", "different_source_refund"})
    void 受取者負担の証拠が同じ承認と元送金に紐づかなければ保留する(String mismatch) {
        var refund = approvedRefund(ESCROW_ID);
        var attempt = recordedPayeeAttempt(refund);
        var event = refundEvent("evt_payee_incomplete", null, 3_160L, 10_250L);
        givenIncompleteChargeEvent(event, refund, attempt);
        var metadata = EscrowRefundRecoveryService.stripeEvidenceMetadata(
                "different_attempt".equals(mismatch) ? attempt.toBuilder().id(UUID.randomUUID()).build() : attempt);
        long gross = "different_gross".equals(mismatch) ? 3_000L : 3_160L;
        String reversalId = "missing_reversal".equals(mismatch) ? null : "trr_linked";
        given(stripePaymentProvider.retrieveEscrowRefund("re_approved")).willReturn(
                payeeRefundEvidence(attempt, gross, reversalId, metadata));
        if ("different_source_refund".equals(mismatch)) {
            given(stripePaymentProvider.retrieveEscrowReversal("tr_original", "trr_linked")).willReturn(
                    new StripePaymentProvider.EscrowReversalDetails("trr_linked", "tr_original", 3_160L, "jpy",
                            java.util.Map.of(), "re_other"));
        }

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING);
        verify(refundRepository, never()).save(any());
        verify(stripePaymentProvider, never()).retrieveTransferDestination(any());
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.IGNORED);
    }

    private EscrowRefundAttempt recordedPayeeAttempt(RefundEntity refund) {
        return recordedPayerAttempt(refund).toBuilder().approvalId(UUID.randomUUID()).feeBearer(FeeBearer.PAYEE)
                .stripeRefundAmount(3_160L).payerDispatchStage(null).stripeTransferReversalId(null).build();
    }

    private StripePaymentProvider.EscrowRefundDetails payeeRefundEvidence(EscrowRefundAttempt attempt, long gross,
            String reversalId, java.util.Map<String, String> metadata) {
        return new StripePaymentProvider.EscrowRefundDetails("re_approved", "succeeded", attempt.getStripePaymentIntentId(),
                attempt.getStripeChargeId(), gross, "jpy", reversalId, metadata);
    }

    @Test
    void 保存した元Chargeと異なるStripe返金は確定しない() {
        var refund = approvedRefund(ESCROW_ID);
        var attempt = recordedPayerAttempt(refund);
        var event = refundEvent("evt_other_charge", null, 3_000L, 10_250L);
        givenIncompleteChargeEvent(event, refund, attempt);
        given(stripePaymentProvider.retrieveEscrowRefund("re_approved")).willReturn(
                stripeRefundEvidence(attempt, "ch_other"));

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING);
        verify(refundRepository, never()).save(any());
        verify(stripePaymentProvider, never()).retrieveRefundableCharge(any());
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.IGNORED);
    }

    @Test
    void 個別Refundを保存していなければStripeの返金を照会しない() {
        var event = refundEvent("evt_no_refund_reference", null, 3_000L, 10_250L);
        var escrow = escrow(EscrowStatus.CAPTURED);
        given(stripePaymentProvider.constructEscrowEvent(any(), any())).willReturn(event);
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc")).willReturn(Optional.of(escrow));
        given(idempotencyService.tryBegin(event.eventId(), event.type(), false)).willReturn(true);
        given(escrowTransactionRepository.findByStripePaymentIntentIdForUpdate("pi_abc")).willReturn(Optional.of(escrow));
        given(refundRepository.findByEscrowTransactionId(ESCROW_ID)).willReturn(List.of());

        assertThat(service.handleChargeRefunded("payload", "sig")).isTrue();

        verify(stripePaymentProvider, never()).retrieveEscrowRefund(any());
        verify(stripePaymentProvider, never()).retrieveRefundableCharge(any());
        verify(idempotencyService).markProcessed(event.eventId(), WebhookProcessStatus.IGNORED);
    }

    @Test
    void 保存済み返金のStripe照会が失敗したときは公式Webhookを再試行できる() {
        var refund = approvedRefund(ESCROW_ID);
        var attempt = recordedPayerAttempt(refund);
        var event = refundEvent("evt_lookup_unavailable", null, 3_000L, 10_250L);
        givenIncompleteChargeEvent(event, refund, attempt);
        given(stripePaymentProvider.retrieveEscrowRefund("re_approved"))
                .willThrow(new BusinessException(PaymentErrorCode.STRIPE_API_ERROR));

        assertThatThrownBy(() -> service.handleChargeRefunded("payload", "sig"))
                .isInstanceOf(StripeWebhookRetryableException.class);

        assertThat(refund.getStatus()).isEqualTo(RefundStatus.PENDING);
        verify(refundRepository, never()).save(any());
        verify(idempotencyService).markFailed(event.eventId());
    }

    private void givenIncompleteChargeEvent(StripePaymentProvider.EscrowWebhookEventInfo event,
            RefundEntity refund, EscrowRefundAttempt attempt) {
        var escrow = escrow(EscrowStatus.PARTIALLY_REFUNDED);
        given(stripePaymentProvider.constructEscrowEvent(any(), any())).willReturn(event);
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc")).willReturn(Optional.of(escrow));
        given(idempotencyService.tryBegin(event.eventId(), event.type(), false)).willReturn(true);
        given(escrowTransactionRepository.findByStripePaymentIntentIdForUpdate("pi_abc")).willReturn(Optional.of(escrow));
        given(refundRepository.findByEscrowTransactionId(ESCROW_ID)).willReturn(List.of(refund));
        given(refundAttempts.findByIdForUpdate(refund.getEscrowRefundAttemptId())).willReturn(Optional.of(attempt));
        given(connectAccounts.findById(escrow.getPayeeConnectAccountId())).willReturn(Optional.of(
                ConnectAccountEntity.builder().stripeAccountId("acct_original").build()));
    }

    private EscrowRefundAttempt recordedPayerAttempt(RefundEntity refund) {
        return EscrowRefundAttempt.builder().id(refund.getEscrowRefundAttemptId()).operation("REFUND")
                .actorUserId(refund.getRefundedByUserId()).escrowId(ESCROW_ID).currency("JPY")
                .refundSequence(1).stripeRefundedBefore(0L).stripeRefundAmount(3_000L).settlementAmount(3_000L)
                .stripePaymentIntentId("pi_abc").stripeChargeId("ch_original").stripeTransferId("tr_original")
                .status(EscrowRefundAttempt.Status.COMPLETED).feeBearer(FeeBearer.PAYER)
                .payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED)
                .stripeTransferReversalId("trr_original").dispatchStartedAt(Instant.parse("2026-12-22T03:00:00Z"))
                .build();
    }

    private StripePaymentProvider.EscrowRefundDetails stripeRefundEvidence(EscrowRefundAttempt attempt, String chargeId) {
        return new StripePaymentProvider.EscrowRefundDetails("re_approved", "succeeded", "pi_abc", chargeId,
                3_000L, "jpy", null, EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt));
    }

    private StripePaymentProvider.EscrowWebhookEventInfo approvedRefundEvent(String eventId) {
        return new StripePaymentProvider.EscrowWebhookEventInfo(
                eventId, "charge.refunded", false, "pi_abc", null, "re_approved", 3_000L, 10_250L,
                java.util.Map.of(), true);
    }

    private RefundEntity approvedRefund(UUID escrowId) {
        return RefundEntity.builder().escrowTransactionId(escrowId).stripeRefundId("re_approved")
                .escrowRefundAttemptId(UUID.randomUUID()).refundedByUserId(7L).amount(3_000L).currency("JPY")
                .reason("cancellation").status(RefundStatus.PENDING).build();
    }

    private void givenRefundEvent(StripePaymentProvider.EscrowWebhookEventInfo event, RefundEntity refund) {
        given(stripePaymentProvider.constructEscrowEvent(any(), any())).willReturn(event);
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        given(idempotencyService.tryBegin(event.eventId(), "charge.refunded", false)).willReturn(true);
        given(escrowTransactionRepository.findByStripePaymentIntentIdForUpdate("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        given(refundRepository.findByStripeRefundId(event.refundId())).willReturn(Optional.of(refund));
    }

    @Test
    @DisplayName("二重受信（同一 event_id）の 2 回目はハンドラを実行しない（冪等）・true 返却")
    void duplicateEvent_noOp() {
        given(stripePaymentProvider.constructEscrowEvent(any(), any()))
                .willReturn(refundEvent("evt_r1", "re_1", 10_000L, 10_250L));
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.CAPTURED)));
        given(idempotencyService.tryBegin("evt_r1", "charge.refunded", false)).willReturn(false);

        boolean handled = service.handleChargeRefunded("payload", "sig");

        assertThat(handled).isTrue();
        verify(escrowTransactionRepository, never()).findByStripePaymentIntentIdForUpdate(any());
        verify(refundRepository, never()).save(any());
        verify(idempotencyService, never()).markProcessed(any(), any());
    }

    @Test
    @DisplayName("既に SUCCEEDED 済みの refund → no-op（refunds も escrow も再保存しない・PROCESSED）")
    void alreadySucceeded_noOp() {
        given(stripePaymentProvider.constructEscrowEvent(any(), any()))
                .willReturn(refundEvent("evt_r3", "re_3", 10_000L, 10_250L));
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.REFUNDED)));
        given(idempotencyService.tryBegin("evt_r3", "charge.refunded", false)).willReturn(true);
        given(escrowTransactionRepository.findByStripePaymentIntentIdForUpdate("pi_abc"))
                .willReturn(Optional.of(escrow(EscrowStatus.REFUNDED)));
        RefundEntity succeeded = RefundEntity.builder().escrowTransactionId(ESCROW_ID).stripeRefundId("re_3")
                .amount(10_000L).currency("JPY").reason("cancellation").status(RefundStatus.SUCCEEDED).build();
        given(refundRepository.findByStripeRefundId("re_3")).willReturn(Optional.of(succeeded));

        boolean handled = service.handleChargeRefunded("payload", "sig");

        assertThat(handled).isTrue();
        verify(refundRepository, never()).save(any());
        verify(escrowTransactionRepository, never()).save(any());
        verify(idempotencyService).markProcessed("evt_r3", WebhookProcessStatus.PROCESSED);
    }

    @Test
    @DisplayName("対象 escrow が無い（会費等の charge.refunded）→ false 返却（委譲元へフォールバック・冪等ゲート消費せず）")
    void noEscrow_returnsFalseForFallback() {
        given(stripePaymentProvider.constructEscrowEvent(any(), any()))
                .willReturn(refundEvent("evt_r4", "re_4", 5_000L, 5_000L));
        given(escrowTransactionRepository.findByStripePaymentIntentId("pi_abc")).willReturn(Optional.empty());

        boolean handled = service.handleChargeRefunded("payload", "sig");

        assertThat(handled).isFalse();
        // フォールバック前提のため冪等ゲートは消費しない（会費側で処理されるべき）。
        verify(idempotencyService, never()).tryBegin(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(refundRepository, never()).save(any());
    }
}
