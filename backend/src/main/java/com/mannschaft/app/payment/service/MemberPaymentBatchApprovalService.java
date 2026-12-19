package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import com.mannschaft.app.payment.recovery.FeeRecoveryBalanceRepository;
import com.mannschaft.app.payment.recovery.FeeRecoveryCalculator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 複数受益者の選択明細すべてを、一つの本人確認に束縛する。 */
@Service
@RequiredArgsConstructor
public class MemberPaymentBatchApprovalService {
    private final MemberPaymentApprovalService singles;
    private final PaymentApprovalService approvals;
    private final ObjectMapper json;
    private final FeeRecoveryBalanceRepository recoveryBalances;

    public record Selection(@NotNull Long beneficiaryUserId, @NotNull Long paymentItemId) { }
    public record Request(@NotEmpty List<@Valid @NotNull Selection> items, UUID transactionId,
                          WebAuthnReauthenticateCompleteRequest assertion, String code) { }
    public record Prepared(UUID transactionId, List<MemberPaymentApprovalService.Prepared> items,
                           long amount, String currency) { }
    public record Cart(PaymentApprovalStore.Binding binding, List<MemberPaymentApprovalService.BatchLine> lines,
                       Prepared prepared) { }

    public Prepared prepare(Request request, PaymentApprovalActor actor) {
        Cart cart = quote(request.items(), actor);
        Prepared p = cart.prepared();
        return new Prepared(approvals.prepare(cart.binding()), p.items(), p.amount(), p.currency());
    }
    public Object begin(Request request, PaymentApprovalActor actor) {
        return approvals.beginPasskey(request.transactionId(), quote(request.items(), actor).binding());
    }
    public void complete(Request request, PaymentApprovalActor actor) {
        approvals.completePasskey(request.transactionId(), quote(request.items(), actor).binding(), request.assertion());
    }
    public Object sendEmail(Request request, PaymentApprovalActor actor) {
        return approvals.sendEmail(request.transactionId(), quote(request.items(), actor).binding());
    }
    public void verifyEmail(Request request, PaymentApprovalActor actor) {
        approvals.verifyEmail(request.transactionId(), quote(request.items(), actor).binding(), request.code());
    }

    public Cart quote(List<Selection> selections, PaymentApprovalActor actor) {
        return quote(selections, actor, null);
    }

    /** 起票済み明細による残高変動を、保存済み配分に固定して元のカートと照合する。 */
    public Cart quote(List<Selection> selections, PaymentApprovalActor actor, Map<Selection, Long> savedRecovery) {
        if (selections == null || selections.isEmpty()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        Set<Selection> unique = new HashSet<>(selections);
        if (unique.size() != selections.size() || unique.contains(null)
                || unique.stream().anyMatch(s -> s.beneficiaryUserId() == null || s.paymentItemId() == null)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        List<Selection> sorted = unique.stream().sorted(Comparator.comparing(Selection::beneficiaryUserId)
                .thenComparing(Selection::paymentItemId)).toList();
        List<MemberPaymentApprovalService.BatchLine> lines = new ArrayList<>();
        Map<UUID, Long> remainingRecovery = new HashMap<>();
        long total = 0;
        try {
            for (Selection selection : sorted) {
                if (savedRecovery != null) {
                    Long recovery = savedRecovery.get(selection);
                    if (recovery == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                    var line = singles.quoteBatchLine(selection.paymentItemId(), selection.beneficiaryUserId(), actor, recovery);
                    lines.add(line);
                    total = Math.addExact(total, line.prepared().amount());
                    continue;
                }
                var current = singles.quoteBatchLine(selection.paymentItemId(), selection.beneficiaryUserId(), actor, null);
                var snapshot = current.snapshot();
                long remaining = remainingRecovery.computeIfAbsent(snapshot.payeeConnectAccountId(), accountId ->
                        recoveryBalances.findByConnectAccountIdAndCurrencyAndDeletedAtIsNull(accountId, "JPY")
                                .map(b -> b.getOutstandingAmount() == null ? 0L : b.getOutstandingAmount()).orElse(0L));
                long allocated = FeeRecoveryCalculator.recoveryToApply(remaining, snapshot.chargeAmount(), snapshot.applicationFeeAmount());
                var line = singles.quoteBatchLine(selection.paymentItemId(), selection.beneficiaryUserId(), actor, allocated);
                var confirmed = line.snapshot();
                if (!snapshot.payeeConnectAccountId().equals(confirmed.payeeConnectAccountId())
                        || !snapshot.stripeAccountId().equals(confirmed.stripeAccountId())
                        || snapshot.chargeAmount() != confirmed.chargeAmount()
                        || snapshot.applicationFeeAmount() != confirmed.applicationFeeAmount()
                        || !snapshot.feePolicy().equals(confirmed.feePolicy())) {
                    throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
                }
                remainingRecovery.put(snapshot.payeeConnectAccountId(), remaining - allocated);
                lines.add(line);
                total = Math.addExact(total, line.prepared().amount());
            }
        } catch (ArithmeticException ex) { throw new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
        if (total <= 0) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        String contents;
        try { contents = json.writeValueAsString(lines); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
        var binding = new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                "MEMBERSHIP_BATCH_CHECKOUT", "MULTI_SCOPE", "CART", total, "JPY", contents,
                "STRIPE_ELEMENT_ONE_TIME");
        return new Cart(binding, List.copyOf(lines), new Prepared(null,
                lines.stream().map(MemberPaymentApprovalService.BatchLine::prepared).toList(), total, "JPY"));
    }
}
