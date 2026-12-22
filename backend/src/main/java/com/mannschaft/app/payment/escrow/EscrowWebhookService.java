package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.WebhookIdempotencyService;
import com.mannschaft.app.payment.WebhookProcessStatus;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.escrow.event.EscrowCapturedEvent;
import com.mannschaft.app.payment.service.PaymentRequestPaymentWebhookService;
import com.mannschaft.app.payment.service.MembershipApprovalAttemptStore;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * F22.1 統一決済 P2-b: 与信系 platform Webhook の受信サービス（設計書 02 §4.2）。
 *
 * <p>Destination Charge の PaymentIntent は platform アカウント上に作成されるため、
 * その状態変化は platform Webhook（{@link StripePaymentProvider#constructEscrowEvent}）で受ける。
 * {@code event_id} 冪等ゲート（{@link WebhookIdempotencyService}）を通してから対象 escrow を
 * {@code stripe_payment_intent_id} で特定し状態を確定する。</p>
 *
 * <p>本波で扱うイベント:</p>
 * <ul>
 *   <li>{@code payment_intent.amount_capturable_updated} → <b>真の与信確定</b>（札主が confirm した＝カード上の
 *       ホールドが立った）。{@link EscrowStatus#PENDING_CONFIRMATION} → {@link EscrowStatus#AUTHORIZED} へ昇格し、
 *       {@code authorized_at} と hold 失効基準 {@code hold_expires_at} を確定する（第一陣 status 意味論の根治）。</li>
 *   <li>{@code payment_intent.canceled} / {@code payment_intent.payment_failed} → {@link EscrowStatus#CANCELLED}
 *       （confirm 前の取消・カード拒否等）。</li>
 *   <li>{@code payment_intent.succeeded} → capture 確定（{@link EscrowStatus#CAPTURED}・{@code captured_at}・
 *       複式記帳 CAPTURE/TRANSFER_OUT/FEE。P2-c 第一波で実装）。</li>
 * </ul>
 *
 * <p>{@code payment_intent.succeeded} は capture 反映の<b>確定/安全網</b>である。通常の謝礼払出は
 * MarketFinalize フックが同期 capture するが、ネットワーク遅延・自動 capture バッチ・即時モード（会費）等で
 * webhook 先着もありうる。既に {@link EscrowStatus#CAPTURED} なら ledger 二重記帳を避け no-op（冪等）にする。
 * 返金（reverse_transfer）は<b>次波（P2-c-2）</b>であり本サービスでは扱わない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class EscrowWebhookService {

    /**
     * AUTHORIZED（真の与信確定）の hold 失効基準（最大7日・設計書 02 §5.1）。
     *
     * <p>第一陣 status 意味論の根治: hold は札主の confirm（amount_capturable_updated）で初めて立つため、
     * {@code hold_expires_at} は authorize 時ではなく本 webhook の AUTHORIZED 昇格時に刻む。</p>
     */
    static final long AUTHORIZED_HOLD_DAYS = 7L;

    private final StripePaymentProvider stripePaymentProvider;
    private final WebhookIdempotencyService idempotencyService;
    private final EscrowTransactionRepository escrowTransactionRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final RefundRepository refundRepository;
    private final EscrowRefundAttemptRepository refundAttempts;
    private final ConnectAccountRepository connectAccounts;
    private final ApplicationEventPublisher eventPublisher;
    private final PaymentRequestPaymentWebhookService paymentRequestPaymentWebhookService;
    private final MembershipApprovalAttemptStore membershipApprovalAttempts;

    /**
     * 与信系 platform Webhook を処理する。署名検証 → {@code event_id} 冪等ゲート → ハンドラの順。
     *
     * @param payload   生リクエストボディ
     * @param sigHeader {@code Stripe-Signature} ヘッダー
     */
    public void handleWebhook(String payload, String sigHeader) {
        StripePaymentProvider.EscrowWebhookEventInfo event =
                stripePaymentProvider.constructEscrowEvent(payload, sigHeader);

        boolean shouldProcess =
                idempotencyService.tryBegin(event.eventId(), event.type(), event.livemode());
        if (!shouldProcess) {
            recoverPreviouslyCapturedMembership(event);
            return;
        }

        WebhookProcessStatus result;
        try {
            result = dispatch(event);
        } catch (RuntimeException e) {
            // 握り潰さない: FAILED を独立コミットで残し、例外を再送出して Stripe 再送に委ねる。
            idempotencyService.markFailed(event.eventId());
            log.warn("Escrow Webhook ハンドラ失敗。FAILED 記録のうえ再送出します: eventId={}, type={}",
                    event.eventId(), event.type(), e);
            throw e;
        }
        idempotencyService.markProcessed(event.eventId(), result);
    }

    /**
     * {@code charge.refunded}（返金確定）を処理する（設計書 02 §6.1）。
     *
     * <p>{@code charge.refunded} は謝礼/会費（escrow）と既存会員費（{@code MemberPaymentEntity}）の両方で発生しうる。
     * 本メソッドは<b>対象 escrow が存在する場合のみ</b>処理し、存在しなければ {@code false} を返して呼び出し元
     * （{@code StripeWebhookService}）が会費側へフォールバックできるようにする。escrow が存在する場合のみ
     * {@code event_id} 冪等ゲートを消費する（会費側 charge.refunded のゲートと競合させない）。</p>
     *
     * <p>返金APIと同じエスクロー行をロックし、待機中に確定した返金行を READ COMMITTED で読む。
     * Chargeに個別Refundが含まれない場合は、保存されたRefund参照と元取引をStripeで照合する。</p>
     *
     * @param payload   生リクエストボディ
     * @param sigHeader {@code Stripe-Signature} ヘッダー
     * @return escrow として処理した場合 {@code true}、対象 escrow が無く会費側へ委譲すべき場合 {@code false}
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean handleChargeRefunded(String payload, String sigHeader) {
        StripePaymentProvider.EscrowWebhookEventInfo event =
                stripePaymentProvider.constructEscrowEvent(payload, sigHeader);

        // 対象 escrow が無ければ会費側へフォールバック（冪等ゲートは消費しない）。
        if (event.paymentIntentId() == null
                || escrowTransactionRepository.findByStripePaymentIntentId(event.paymentIntentId()).isEmpty()) {
            log.info("charge.refunded だが対象 escrow なし。会費側へフォールバック: piId={}", event.paymentIntentId());
            return false;
        }

        boolean shouldProcess = idempotencyService.tryBegin(event.eventId(), event.type(), event.livemode());
        if (!shouldProcess) {
            return true;
        }

        WebhookProcessStatus result;
        try {
            result = applyChargeRefunded(event);
        } catch (RuntimeException e) {
            idempotencyService.markFailed(event.eventId());
            log.warn("charge.refunded ハンドラ失敗。FAILED 記録のうえ再送出します: eventId={}", event.eventId(), e);
            throw e;
        }
        idempotencyService.markProcessed(event.eventId(), result);
        return true;
    }

    /**
     * {@code charge.refunded} 本処理: 対象 {@code refunds} を {@code SUCCEEDED} 確定し、累計が額面に達したか否かで
     * escrow を {@link EscrowStatus#REFUNDED}/{@link EscrowStatus#PARTIALLY_REFUNDED} へ確定する。
     *
     * <p>既に {@code SUCCEEDED} 済みの refund は二重確定しない（冪等 no-op）。escrow 行ロックで二重処理を防ぐ。</p>
     */
    private WebhookProcessStatus applyChargeRefunded(StripePaymentProvider.EscrowWebhookEventInfo event) {
        EscrowTransactionEntity escrow = findEscrowForUpdateOrNull(event.paymentIntentId());
        if (escrow == null) {
            return WebhookProcessStatus.IGNORED;
        }

        if (event.refundId() == null) {
            return reconcileRecordedRefunds(escrow);
        }

        RefundEntity refund = refundRepository.findByStripeRefundId(event.refundId()).orElse(null);
        if (refund == null) {
            // refund 行が未登録（refund API 経由でない外部返金等）。症状を隠さず情報ログを残し IGNORED。
            log.info("charge.refunded だが対応する refunds 行が未登録: refundId={}, piId={}",
                    event.refundId(), event.paymentIntentId());
            return WebhookProcessStatus.IGNORED;
        }
        if (!escrow.getId().equals(refund.getEscrowTransactionId())) {
            log.info("charge.refunded の返金とエスクローが一致しません refundId={}, escrowId={}",
                    event.refundId(), escrow.getId());
            return WebhookProcessStatus.IGNORED;
        }
        if (refund.getEscrowRefundAttemptId() != null
                && (!event.refundId().equals(refund.getStripeRefundId())
                    || !event.hasSucceededRefundSnapshot() || refund.getStatus() == RefundStatus.FAILED)) {
            log.info("個別のエスクロー返金の成功を確認できません refundId={}", event.refundId());
            return WebhookProcessStatus.IGNORED;
        }
        if (refund.getStatus() == RefundStatus.SUCCEEDED) {
            log.info("charge.refunded だが既に SUCCEEDED 済み（冪等 no-op）: refundId={}", event.refundId());
            return WebhookProcessStatus.PROCESSED;
        }

        recordRefundSucceeded(escrow, refund);
        return WebhookProcessStatus.PROCESSED;
    }

    /** 個別Refundがない署名イベントで、同じエスクローの保存済み返金を照会する。 */
    private WebhookProcessStatus reconcileRecordedRefunds(EscrowTransactionEntity escrow) {
        boolean processed = false;
        for (var refund : refundRepository.findByEscrowTransactionId(escrow.getId())) {
            if (refund.getStatus() != RefundStatus.PENDING || refund.getEscrowRefundAttemptId() == null) continue;

            var attempt = refundAttempts.findByIdForUpdate(refund.getEscrowRefundAttemptId()).orElse(null);
            if (attempt == null || attempt.getFeeBearer() == null
                    || !escrow.getId().equals(attempt.getEscrowId())
                    || !escrow.getStripePaymentIntentId().equals(attempt.getStripePaymentIntentId())
                    || !Objects.equals(refund.getRefundedByUserId(), attempt.getActorUserId())
                    || !Objects.equals(refund.getAmount(), attempt.getSettlementAmount())
                    || !escrow.getCurrency().equalsIgnoreCase(attempt.getCurrency())
                    || !escrow.getCurrency().equalsIgnoreCase(refund.getCurrency())) continue;

            var destination = connectAccounts.findById(escrow.getPayeeConnectAccountId())
                    .map(ConnectAccountEntity::getStripeAccountId).orElse(null);
            if (destination == null || destination.isBlank()) continue;

            try {
                boolean succeeded = switch (attempt.getFeeBearer()) {
                    case PAYER -> EscrowRefundWithdrawalEvidenceService.readSucceeded(
                            stripePaymentProvider, attempt, refund.getStripeRefundId()).isPresent();
                    case PAYEE -> hasSucceededPayeeRefund(attempt, refund.getStripeRefundId());
                };
                if (succeeded && destination.equals(
                        stripePaymentProvider.retrieveTransferDestination(attempt.getStripeTransferId()))) {
                    recordRefundSucceeded(escrow, refund);
                    processed = true;
                }
            } catch (BusinessException e) {
                if (e.getErrorCode() != PaymentErrorCode.STRIPE_API_ERROR) throw e;
                throw new StripeWebhookRetryableException("個別エスクロー返金のStripe照会を再試行します", e);
            }
        }
        return processed ? WebhookProcessStatus.PROCESSED : WebhookProcessStatus.IGNORED;
    }

    /** 受取者負担の個別返金と元送金の紐付きを確認する。手数料や未記帳試行の確認には使わない。 */
    private boolean hasSucceededPayeeRefund(EscrowRefundAttempt attempt, String refundId) {
        if (refundId == null || refundId.isBlank() || attempt.getApprovalId() == null
                || attempt.getStatus() != EscrowRefundAttempt.Status.COMPLETED || !"REFUND".equals(attempt.getOperation())
                || attempt.getDispatchStartedAt() == null || attempt.getActorUserId() == null
                || attempt.getRefundSequence() == null || attempt.getStripeRefundAmount() == null
                || attempt.getStripeRefundAmount() <= 0 || attempt.getStripeChargeId() == null
                || attempt.getStripeChargeId().isBlank() || attempt.getStripeTransferId() == null
                || attempt.getStripeTransferId().isBlank()) return false;

        var refund = stripePaymentProvider.retrieveEscrowRefund(refundId);
        if (refund == null || !refundId.equals(refund.refundId()) || !"succeeded".equals(refund.status())
                || !attempt.getStripePaymentIntentId().equals(refund.paymentIntentId())
                || !attempt.getStripeChargeId().equals(refund.chargeId())
                || !attempt.getCurrency().equalsIgnoreCase(refund.currency())
                || attempt.getStripeRefundAmount() != refund.amountMinor()
                || !EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt).equals(refund.metadata())
                || refund.transferReversalId() == null || refund.transferReversalId().isBlank()) return false;

        var reversal = stripePaymentProvider.retrieveEscrowReversal(attempt.getStripeTransferId(), refund.transferReversalId());
        return reversal != null && refund.transferReversalId().equals(reversal.reversalId())
                && refundId.equals(reversal.sourceRefundId()) && attempt.getStripeTransferId().equals(reversal.transferId())
                && attempt.getCurrency().equalsIgnoreCase(reversal.currency());
    }

    /** エスクロー行をロックし、個別成功を確認した呼出元が既存の結果を反映する。 */
    void recordRefundSucceeded(EscrowTransactionEntity escrow, RefundEntity refund) {
        refund.setStatus(RefundStatus.SUCCEEDED);
        refundRepository.save(refund);

        // 支払者負担モデル（02 §6.1）: refunds.amount は「支払者へ戻した額＝transferAmount ベース」。
        // 返金の上限は受取側が受け取った正味＝transferAmount（amount − application_fee）であり、額面ではない。
        // 累計（SUCCEEDED 済み）が transferAmount に達したか否かで escrow 状態を確定する（refund API と整合）。
        long transferAmount = escrow.getAmount() - escrow.getApplicationFeeAmount();
        long totalRefunded = refundRepository.findByEscrowTransactionId(escrow.getId()).stream()
                .filter(r -> r.getStatus() == RefundStatus.SUCCEEDED)
                .mapToLong(RefundEntity::getAmount)
                .sum();
        EscrowStatus newStatus = totalRefunded >= transferAmount ? EscrowStatus.REFUNDED : EscrowStatus.PARTIALLY_REFUNDED;
        if (escrow.getStatus() != newStatus) {
            escrow.setStatus(newStatus);
            escrowTransactionRepository.save(escrow);
        }
        log.info("エスクロー返金確定: escrowId={}, refundId={}, status={}, 累計={}/{}（transferベース）",
                escrow.getId(), refund.getStripeRefundId(), newStatus, totalRefunded, transferAmount);
    }

    private WebhookProcessStatus dispatch(StripePaymentProvider.EscrowWebhookEventInfo event) {
        if (event.paymentIntentId() != null && event.metadata().containsKey("paymentAttemptId")) {
            paymentRequestPaymentWebhookService.requireEscrowAttachmentForPaymentRequest(
                    event.paymentIntentId(), event.metadata());
        }
        return switch (event.type()) {
            case "payment_intent.amount_capturable_updated" -> applyAmountCapturable(event.paymentIntentId());
            case "payment_intent.canceled" ->
                    applyCanceled(event.paymentIntentId(), event.type());
            case "payment_intent.payment_failed" -> event.metadata().containsKey("paymentAttemptId")
                    ? applyPaymentRequestFailure(event.paymentIntentId())
                    : applyCanceled(event.paymentIntentId(), event.type());
            case "payment_intent.succeeded" -> applySucceeded(event);
            default -> {
                log.info("未対応の Escrow Webhook イベント: type={}", event.type());
                yield WebhookProcessStatus.IGNORED;
            }
        };
    }

    /**
     * {@code payment_intent.amount_capturable_updated}（札主が confirm し<b>真の与信が立った</b>）→ AUTHORIZED へ昇格する。
     *
     * <p>第一陣 status 意味論の根治: manual-capture PI は札主の confirm で初めて amount_capturable が立つ。
     * 本イベントが「confirm 完了＝真の与信確定」のシグナルであり、{@link EscrowStatus#PENDING_CONFIRMATION}
     * （PI 作成済・confirm 待ち）を {@link EscrowStatus#AUTHORIZED}（capture 可能）へ昇格させる。HELD から
     * onboarding 完了で confirm に至ったケースもここで AUTHORIZED 化する。昇格時に {@code authorized_at} と
     * hold 失効基準 {@code hold_expires_at} を確定する（authorize 時には立てない・与信が立つまで未確定のため）。
     * 既に AUTHORIZED（再送）も冪等に AUTHORIZED のまま。CAPTURED 等の後段状態は触らない。</p>
     */
    private WebhookProcessStatus applyAmountCapturable(String paymentIntentId) {
        EscrowTransactionEntity escrow = findEscrowOrNull(paymentIntentId);
        if (escrow == null) {
            return WebhookProcessStatus.IGNORED;
        }
        // PENDING_CONFIRMATION（confirm 待ち）/HELD（onboarding 完了）/AUTHORIZED（再送・冪等）から AUTHORIZED を確定。
        if (escrow.getStatus() == EscrowStatus.PENDING_CONFIRMATION
                || escrow.getStatus() == EscrowStatus.HELD
                || escrow.getStatus() == EscrowStatus.AUTHORIZED) {
            LocalDateTime now = LocalDateTime.now();
            escrow.setStatus(EscrowStatus.AUTHORIZED);
            if (escrow.getAuthorizedAt() == null) {
                escrow.setAuthorizedAt(now);
            }
            if (escrow.getHoldExpiresAt() == null) {
                // hold は confirm（真の与信）で立つため、ここで失効基準（最大7日）を刻む（02 §5.1）。
                escrow.setHoldExpiresAt(now.plusDays(AUTHORIZED_HOLD_DAYS));
            }
            escrowTransactionRepository.save(escrow);
            log.info("真の与信確定（amount_capturable_updated・札主 confirm 完了）: escrowId={}, piId={}",
                    escrow.getId(), paymentIntentId);
        } else {
            log.info("amount_capturable_updated だが対象 escrow は後段状態のため無視: escrowId={}, status={}",
                    escrow.getId(), escrow.getStatus());
        }
        return WebhookProcessStatus.PROCESSED;
    }

    /**
     * {@code payment_intent.canceled} / {@code payment_intent.payment_failed} → CANCELLED へ遷移する。
     *
     * <p>capture 前（{@link EscrowStatus#PENDING_CONFIRMATION}＝confirm 前のキャンセル/カード拒否、
     * {@link EscrowStatus#AUTHORIZED}＝与信成立後の札下げ/失効、{@link EscrowStatus#HELD}）からのみ取消する。
     * 課金は起きていないため refunds には記録しない（与信取消・02 §6.1）。CAPTURED 等の後段状態は触らない。</p>
     */
    private WebhookProcessStatus applyCanceled(
            String paymentIntentId,
            String eventType) {
        EscrowTransactionEntity escrow = findEscrowOrNull(paymentIntentId);
        if (escrow == null) {
            return WebhookProcessStatus.IGNORED;
        }
        if (escrow.getStatus() == EscrowStatus.CANCELLED) {
            // 既に取消済み（冪等）。
            return WebhookProcessStatus.PROCESSED;
        }
        if (escrow.getStatus() == EscrowStatus.PENDING_CONFIRMATION
                || escrow.getStatus() == EscrowStatus.AUTHORIZED
                || escrow.getStatus() == EscrowStatus.HELD) {
            escrow.setStatus(EscrowStatus.CANCELLED);
            escrow.setCancelledAt(LocalDateTime.now());
            escrowTransactionRepository.save(escrow);
            paymentRequestPaymentWebhookService.fail(paymentIntentId, eventType);
            log.info("与信取消（payment_intent.canceled/payment_failed）: escrowId={}, piId={}",
                    escrow.getId(), paymentIntentId);
        } else {
            log.info("payment_intent.canceled/payment_failed だが対象 escrow は後段状態のため無視: escrowId={}, status={}",
                    escrow.getId(), escrow.getStatus());
        }
        return WebhookProcessStatus.PROCESSED;
    }

    /** P7 のカード失敗は同じ PaymentIntent を再確認できるため、終端化せず再試行可能なまま保つ。 */
    private WebhookProcessStatus applyPaymentRequestFailure(String paymentIntentId) {
        EscrowTransactionEntity escrow = findEscrowOrNull(paymentIntentId);
        if (escrow == null) {
            return WebhookProcessStatus.IGNORED;
        }
        paymentRequestPaymentWebhookService.noteRetryableFailure(
                paymentIntentId, "payment_intent.payment_failed");
        return WebhookProcessStatus.PROCESSED;
    }

    /**
     * {@code payment_intent.succeeded}（capture 確定）→ CAPTURED へ確定し複式記帳を追記する（設計書 02 §5.3）。
     *
     * <p>既に {@link EscrowStatus#CAPTURED}（MarketFinalize フックの同期 capture が先着済み等）なら ledger
     * 二重記帳を避け no-op（冪等）。AUTHORIZED/HELD（webhook 先着・即時モード等）なら CAPTURED 化し、
     * {@code captured_at} と CAPTURE/TRANSFER_OUT/FEE を記帳する（借方合計＝貸方合計・01 §3.3）。</p>
     *
     * <p><b>完了時即時払い（第三陣-b 7日超 fallback・02 §5.1）:</b> {@link EscrowStatus#DEFERRED} から最終認証で
     * 起票した即時払いは {@link EscrowCaptureMode#AUTOMATIC} の PaymentIntent で、会費 charge() と同じく
     * {@link EscrowStatus#AUTHORIZED}（PI 作成済・succeeded 待ち）に置かれる。AUTOMATIC PI は札主が confirm すると
     * （manual の amount_capturable 段を経ず）直接 {@code payment_intent.succeeded} を発火するため、本ハンドラの
     * 既存 AUTHORIZED 経路がそのまま CAPTURED 化＋記帳する（追加分岐は不要）。</p>
     *
     * <p>会費では売上確定・仕訳と会費の反映を同じトランザクションで確定する。
     * {@link EscrowCapturedEvent} は決済ドメイン内の連携に使い、会費投影はリスナーで実行する。</p>
     */
    private WebhookProcessStatus applySucceeded(StripePaymentProvider.EscrowWebhookEventInfo event) {
        String paymentIntentId = event.paymentIntentId();
        // 同期 capture と webhook を直列化してから状態と署名済み決済内容を照合する。
        EscrowTransactionEntity escrow = findEscrowForUpdateOrNull(paymentIntentId);
        if (escrow == null) {
            requireAttachedInitialMembershipIfAuthorized(event);
            return WebhookProcessStatus.IGNORED;
        }
        boolean membership = escrow.getSourceKind() == EscrowSourceKind.MEMBERSHIP;
        if (membership && !matchesMembershipCapture(escrow, event)) {
            log.warn("会費売上を確定できません。署名済み決済内容とエスクローの明細が不一致です: escrowId={}", escrow.getId());
            return WebhookProcessStatus.IGNORED;
        }
        if (escrow.getStatus() == EscrowStatus.CAPTURED) {
            if (membership) publishCaptured(escrow);
            return WebhookProcessStatus.PROCESSED;
        }
        if (escrow.getStatus() == EscrowStatus.AUTHORIZED || escrow.getStatus() == EscrowStatus.HELD) {
            escrow.setStatus(EscrowStatus.CAPTURED);
            escrow.setCapturedAt(LocalDateTime.now());
            escrowTransactionRepository.save(escrow);

            long captureAmount = escrow.getAmount();
            long feeAmount = escrow.getApplicationFeeAmount();
            long transferOut = captureAmount - feeAmount;
            List<LedgerEntryEntity> entries = LedgerEntryBuilder.forTransaction(escrow.getId(), escrow.getCurrency())
                    .debit(LedgerEntryType.CAPTURE, LedgerAccount.ESCROW, captureAmount, paymentIntentId)
                    .credit(LedgerEntryType.TRANSFER_OUT, LedgerAccount.PAYEE, transferOut, paymentIntentId)
                    .credit(LedgerEntryType.FEE, LedgerAccount.PLATFORM_FEE, feeAmount, paymentIntentId)
                    .build();
            ledgerEntryRepository.saveAll(entries);
            paymentRequestPaymentWebhookService.succeed(paymentIntentId);
            log.info("payment_intent.succeeded → capture 確定 CAPTURED: escrowId={}, piId={}, capture={}, transfer={}, fee={}",
                    escrow.getId(), paymentIntentId, captureAmount, transferOut, feeAmount);

            publishCaptured(escrow);
        } else {
            log.info("payment_intent.succeeded だが対象 escrow は capture 不能状態のため無視: escrowId={}, status={}",
                    escrow.getId(), escrow.getStatus());
        }
        return WebhookProcessStatus.PROCESSED;
    }

    /** 旧コールバックで確定したエスクローだけを照合し、会費投影を収束させる。 */
    private void recoverPreviouslyCapturedMembership(StripePaymentProvider.EscrowWebhookEventInfo event) {
        if (!"payment_intent.succeeded".equals(event.type()) || !"succeeded".equals(event.paymentIntentStatus())
                || event.paymentIntentReceivedMinor() == null || event.paymentIntentCurrency() == null) {
            return;
        }
        var escrow = findEscrowForUpdateOrNull(event.paymentIntentId());
        if (escrow != null && escrow.getSourceKind() == EscrowSourceKind.MEMBERSHIP
                && escrow.getStatus() == EscrowStatus.CAPTURED && escrow.getCapturedAt() != null
                && matchesMembershipCapture(escrow, event)) {
            publishCaptured(escrow);
        }
    }

    private boolean matchesMembershipCapture(EscrowTransactionEntity escrow,
            StripePaymentProvider.EscrowWebhookEventInfo event) {
        return "succeeded".equals(event.paymentIntentStatus())
                && Objects.equals(escrow.getStripePaymentIntentId(), event.paymentIntentId())
                && Objects.equals(escrow.getAmount(), event.paymentIntentReceivedMinor())
                && escrow.getCurrency() != null && escrow.getCurrency().equalsIgnoreCase(event.paymentIntentCurrency())
                && escrow.getPayerStripeCustomerId() != null && !escrow.getPayerStripeCustomerId().isBlank()
                && escrow.getPayerStripeCustomerId().equals(event.paymentIntentCustomer());
    }

    private void requireAttachedInitialMembershipIfAuthorized(StripePaymentProvider.EscrowWebhookEventInfo event) {
        String key = event.requestIdempotencyKey();
        if (!"succeeded".equals(event.paymentIntentStatus()) || event.paymentIntentId() == null
                || event.paymentIntentId().isBlank() || event.paymentIntentReceivedMinor() == null
                || event.paymentIntentReceivedMinor() <= 0 || !"JPY".equalsIgnoreCase(event.paymentIntentCurrency())
                || event.paymentIntentCustomer() == null || event.paymentIntentCustomer().isBlank()
                || event.paymentIntentDestination() == null || event.paymentIntentDestination().isBlank()
                || key == null || !key.startsWith(MembershipApprovalAttemptStore.INITIAL_STRIPE_KEY_PREFIX)) return;

        String suffix = key.substring(MembershipApprovalAttemptStore.INITIAL_STRIPE_KEY_PREFIX.length());
        UUID id;
        try {
            id = UUID.fromString(suffix);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        if (id.toString().equals(suffix) && membershipApprovalAttempts.matchesStartedInitialCapture(id,
                event.paymentIntentCustomer(), event.paymentIntentReceivedMinor(), event.paymentIntentDestination())) {
            throw new StripeWebhookRetryableException("承認済みの初回会費とエスクローの連結を待っています");
        }
    }

    private void publishCaptured(EscrowTransactionEntity escrow) {
        eventPublisher.publishEvent(new EscrowCapturedEvent(escrow.getId(), escrow.getSourceKind()));
    }

    private EscrowTransactionEntity findEscrowOrNull(String paymentIntentId) {
        if (paymentIntentId == null) {
            log.warn("Escrow Webhook に paymentIntentId が含まれていません");
            return null;
        }
        return escrowTransactionRepository.findByStripePaymentIntentId(paymentIntentId).orElseGet(() -> {
            log.info("paymentIntentId に対応する escrow が未登録。無視します: piId={}", paymentIntentId);
            return null;
        });
    }

    /**
     * capture × webhook の二重記帳防止のため、escrow 行を {@code PESSIMISTIC_WRITE} ロックして取得する
     * （read-then-write 直列化・02 §5.3）。{@code payment_intent.succeeded}（capture 確定）でのみ用いる。
     */
    private EscrowTransactionEntity findEscrowForUpdateOrNull(String paymentIntentId) {
        if (paymentIntentId == null) {
            log.warn("Escrow Webhook に paymentIntentId が含まれていません");
            return null;
        }
        return escrowTransactionRepository.findByStripePaymentIntentIdForUpdate(paymentIntentId).orElseGet(() -> {
            log.info("paymentIntentId に対応する escrow が未登録。無視します: piId={}", paymentIntentId);
            return null;
        });
    }
}
