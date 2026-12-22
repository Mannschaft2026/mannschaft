package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.BulkCheckoutResponse;
import com.mannschaft.app.payment.dto.BulkCheckoutResultItem;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** 一度承認したカートを耐久化し、明細ごとに同じ試行を安全に再送する。 */
@Service
@RequiredArgsConstructor
public class MemberPaymentBatchCheckoutService {
    private final MemberPaymentBatchApprovalService carts;
    private final MemberPaymentBatchAttemptService batches;
    private final MemberPaymentApprovalAttemptService attempts;
    private final MemberPaymentApprovalService singles;
    private final PaymentItemAccessFacade access;
    private final PaymentApprovalService approvals;
    private final ConnectChargeService charges;
    private final StringRedisTemplate redis;

    public record LineResult(UUID lineId, Long beneficiaryUserId, Long paymentItemId, Long memberPaymentId) { }
    public record OpenResult(UUID transactionId, List<LineResult> lines) { }

    /**
     * 後見まとめ払いは元の項目順と省略理由を返す。本人確認は共有のカート準備で提示した購入可能な明細に適用する。
     * 購入可能な明細が増減していた場合は、元の承認を別の明細集合へ流用できない。
     */
    public BulkCheckoutResponse checkoutLegacy(BulkCheckoutRequest request, PaymentApprovalActor actor) {
        List<Long> itemIds = request.paymentItemIds();
        if (new HashSet<>(itemIds).size() != itemIds.size() || itemIds.stream().anyMatch(java.util.Objects::isNull)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        var selected = new ArrayList<MemberPaymentBatchApprovalService.Selection>();
        var results = new HashMap<Long, BulkCheckoutResultItem>();
        for (Long itemId : itemIds) {
            try {
                singles.quoteBatchLine(itemId, request.beneficiaryUserId(), actor, null);
                selected.add(new MemberPaymentBatchApprovalService.Selection(request.beneficiaryUserId(), itemId));
            } catch (BusinessException rejection) {
                results.put(itemId, BulkCheckoutResultItem.skipped(itemId, skipReason(rejection)));
            }
        }
        if (!selected.isEmpty()) {
            var cart = new MemberPaymentBatchApprovalService.Request(selected, request.approvalId(), null, null);
            for (var line : open(cart, actor).lines()) {
                Long itemId = line.paymentItemId();
                try {
                    if (line.memberPaymentId() == null) checkoutLine(cart, line.lineId(), actor);
                    results.put(itemId, BulkCheckoutResultItem.checkedOut(itemId));
                } catch (BusinessException rejection) {
                    results.put(itemId, BulkCheckoutResultItem.skipped(itemId, skipReason(rejection)));
                }
            }
        }
        return new BulkCheckoutResponse(itemIds.stream().map(results::get).toList());
    }

    private String skipReason(BusinessException failure) {
        var code = failure.getErrorCode();
        if (code == PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND) return "ITEM_NOT_FOUND";
        if (code == MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED) return "NOT_AUTHORIZED";
        if (code == MembershipBillingErrorCode.MEMBERSHIP_ALREADY_PAID) return "ALREADY_PAID";
        if (code == ConnectPaymentErrorCode.ONBOARDING_NOT_READY) return "CONNECT_NOT_READY";
        return "ERROR";
    }

    public OpenResult open(MemberPaymentBatchApprovalService.Request request, PaymentApprovalActor actor) {
        var batch = resolve(request, actor);
        return new OpenResult(batch.approvalId(), batch.lines().stream().map(line -> new LineResult(
                line.lineId(), line.beneficiaryId(), line.itemId(), line.memberPaymentId())).toList());
    }

    public ConnectCheckoutResponse checkoutLine(MemberPaymentBatchApprovalService.Request request,
                                                 UUID lineId, PaymentApprovalActor actor) {
        var batch = resolve(request, actor);
        var line = batch.lines().stream().filter(l -> l.lineId().equals(lineId)).findFirst()
                .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        String key = "batch-" + batch.approvalId() + "-" + lineId;
        var child = attempts.find(lineId);
        if (child == null || "ABANDONED".equals(child.state())) {
            if (line.memberPaymentId() != null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            // 先行明細の成否で受領側回収額が変わっていないことを、新規子試行の前に確認する。
            try {
                requireCurrentLine(line, actor, null);
            } catch (BusinessException failure) {
                if (failure.getErrorCode() == PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND
                        && isSending(attempts.find(lineId))) {
                    throw reconcileSendingFailure(failure);
                }
                throw failure;
            }
            if (child == null) {
                attempts.reserve(lineId, line.itemId(), line.beneficiaryId(), actor, key, batch.binding(),
                        line.original().snapshot(), line.original().donation());
            } else {
                attempts.reopen(lineId, line.itemId(), line.beneficiaryId(), actor, key, batch.binding(),
                        line.original().donation());
            }
        }
        final boolean[] startedNow = {false};
        final boolean[] alreadySending = {isSending(child)};
        MemberPaymentApprovalAttemptService.Attempt attempt;
        try {
            attempt = attempts.startSending(lineId, locked -> {
                alreadySending[0] = isSending(locked);
                var currentBatch = validateExisting(request, actor, batch.approvalId());
                attempts.requireSame(locked, lineId, line.itemId(), line.beneficiaryId(), actor, key, currentBatch.binding());
                // 送信開始済みの再送だけは、元の子試行に保存した回収額で照合する。
                try {
                    requireCurrentLine(line, actor, alreadySending[0] ? line.original().snapshot().recoveryAmount() : null);
                } catch (BusinessException failure) {
                    throw alreadySending[0] ? reconcileSendingFailure(failure) : failure;
                }
                if (!alreadySending[0]) {
                    requireRedisAvailable();
                    startedNow[0] = true;
                }
            });
        } catch (RuntimeException failure) {
            if (!alreadySending[0]) attempts.abandonReserved(lineId, actor, key);
            throw failure;
        }
        String stripeKey = "approval-" + lineId;
        boolean hasEscrow = charges.hasExistingIdempotencyKey(stripeKey);
        if (!hasEscrow) {
            if (!MemberPaymentRetryWindow.permits(false, attempt.sendingStartedAt(), Instant.now())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if (!startedNow[0]) requireRedisAvailable();
        }
        ConnectCheckoutResponse result;
        try {
            result = access.createApprovedConnectCheckout(line.itemId(), line.beneficiaryId(),
                    actor.userId(), stripeKey, attempt.snapshot());
        } catch (BusinessException failure) {
            // SENDING は先行リクエストも使う。対象外になっても未送信と断定してはならない。
            throw reconcileSendingFailure(failure);
        }
        attempts.recordPayment(lineId, result.getMemberPaymentId());
        batches.recordPayment(batch.approvalId(), lineId, result.getMemberPaymentId(), actor);
        return result;
    }

    private MemberPaymentBatchAttemptService.Batch resolve(MemberPaymentBatchApprovalService.Request request,
                                                            PaymentApprovalActor actor) {
        UUID id = request.transactionId();
        if (id == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        var existing = batches.findOwned(id, actor);
        if (existing == null) {
            var cart = carts.quote(request.items(), actor);
            approvals.consume(id, cart.binding());
            batches.reserve(id, actor, cart);
        }
        return validateExisting(request, actor, id);
    }

    private MemberPaymentBatchAttemptService.Batch validateExisting(MemberPaymentBatchApprovalService.Request request,
                                                                     PaymentApprovalActor actor, UUID id) {
        var batch = batches.findOwned(id, actor);
        if (batch == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        var originalSelections = new HashSet<MemberPaymentBatchApprovalService.Selection>();
        for (var line : batch.lines()) {
            originalSelections.add(new MemberPaymentBatchApprovalService.Selection(line.beneficiaryId(), line.itemId()));
        }
        var supplied = request.items();
        // 保存済みの承認は元の全明細に束縛する。現在の権原・見積りは送信対象の子明細で照合する。
        if (supplied == null || supplied.size() != originalSelections.size()
                || !originalSelections.equals(new HashSet<>(supplied))) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        return batch;
    }

    private void requireCurrentLine(MemberPaymentBatchAttemptService.Line line, PaymentApprovalActor actor,
                                    Long recoveryOverride) {
        var current = singles.quoteBatchLine(line.itemId(), line.beneficiaryId(), actor, recoveryOverride);
        if (!line.original().equals(current)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }

    private boolean isSending(MemberPaymentApprovalAttemptService.Attempt attempt) {
        return attempt != null && "SENDING".equals(attempt.state());
    }

    private BusinessException reconcileSendingFailure(BusinessException failure) {
        return failure.getErrorCode() == PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND
                ? new BusinessException(PaymentApprovalErrorCode.REQUIRED, failure)
                : failure;
    }

    private void requireRedisAvailable() {
        String pong = redis.execute((RedisCallback<String>) connection -> connection.ping());
        if (!"PONG".equalsIgnoreCase(pong)) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
