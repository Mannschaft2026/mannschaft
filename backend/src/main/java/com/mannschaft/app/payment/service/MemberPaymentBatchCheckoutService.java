package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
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
            var live = singles.quoteBatchLine(line.itemId(), line.beneficiaryId(), actor, null);
            if (!live.snapshot().equals(line.original().snapshot())) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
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
        MemberPaymentApprovalAttemptService.Attempt attempt;
        try {
            attempt = attempts.startSending(lineId, locked -> {
                var currentBatch = validateExisting(request, actor, batch.approvalId());
                attempts.requireSame(locked, lineId, line.itemId(), line.beneficiaryId(), actor, key, currentBatch.binding());
                if ("RESERVED".equals(locked.state())) {
                    var live = singles.quoteBatchLine(line.itemId(), line.beneficiaryId(), actor, null);
                    if (!live.snapshot().equals(line.original().snapshot())) {
                        throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                    }
                    requireRedisAvailable();
                    startedNow[0] = true;
                }
            });
        } catch (RuntimeException failure) {
            attempts.abandonReserved(lineId, actor, key);
            throw failure;
        }
        String stripeKey = "approval-" + lineId;
        boolean hasEscrow = charges.hasExistingIdempotencyKey(stripeKey);
        if (!hasEscrow) {
            if (!MemberPaymentRetryWindow.permits(false, attempt.sendingStartedAt(), LocalDateTime.now(ZoneOffset.UTC))) {
                throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
            }
            if (!startedNow[0]) requireRedisAvailable();
        }
        ConnectCheckoutResponse result = access.createApprovedConnectCheckout(line.itemId(), line.beneficiaryId(),
                actor.userId(), stripeKey, attempt.snapshot());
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
        var savedRecovery = new HashMap<MemberPaymentBatchApprovalService.Selection, Long>();
        for (var line : batch.lines()) {
            savedRecovery.put(new MemberPaymentBatchApprovalService.Selection(line.beneficiaryId(), line.itemId()),
                    line.original().snapshot().recoveryAmount());
        }
        var current = carts.quote(request.items(), actor, savedRecovery);
        if (!batch.binding().equals(current.binding()) || batch.lines().size() != current.lines().size()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        return batch;
    }

    private void requireRedisAvailable() {
        String pong = redis.execute((RedisCallback<String>) connection -> connection.ping());
        if (!"PONG".equalsIgnoreCase(pong)) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
