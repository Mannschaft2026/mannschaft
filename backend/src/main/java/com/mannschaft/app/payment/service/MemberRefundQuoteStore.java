package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** 管理者が明示的に準備した Stripe 残額を、承認の元期限内だけ保持する。 */
@Service
@RequiredArgsConstructor
public class MemberRefundQuoteStore {
    private static final Duration LIFETIME = Duration.ofMinutes(5);
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final SecretTokenVault vault = new SecretTokenVault();

    public record Draft(Long userId, String sessionHash, Long paymentId,
                        StripePaymentProvider.RefundableCharge charge, String bindingHash, UUID recoveryAttemptId,
                        PaymentApprovalStore.Binding binding) { }

    public void save(UUID approvalId, PaymentApprovalActor actor, Long paymentId,
                     StripePaymentProvider.RefundableCharge charge, String bindingHash, PaymentApprovalStore.Binding binding) {
        try {
            String value = mapper.writeValueAsString(new Draft(actor.userId(), actor.sessionHash(), paymentId, charge, bindingHash, null, binding));
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(approvalId), value, LIFETIME))) throw required();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("会費返金見積を保存できません", e);
        }
    }

    public void saveRecovery(UUID approvalId, PaymentApprovalActor actor, Long paymentId,
                             StripePaymentProvider.RefundableCharge charge, String bindingHash, UUID attemptId,
                             PaymentApprovalStore.Binding binding) {
        try {
            String value = mapper.writeValueAsString(new Draft(actor.userId(), actor.sessionHash(), paymentId, charge, bindingHash, attemptId, binding));
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(approvalId), value, LIFETIME))) throw required();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("返金復旧見積を保存できません", e);
        }
    }

    public Draft require(UUID approvalId, PaymentApprovalActor actor, Long paymentId) {
        if (approvalId == null || actor == null || actor.userId() == null || actor.sessionHash() == null) throw required();
        String value = redis.opsForValue().get(key(approvalId));
        if (value == null) throw required();
        try {
            Draft draft = mapper.readValue(value, Draft.class);
            if (!Objects.equals(draft.userId(), actor.userId()) || !Objects.equals(draft.sessionHash(), actor.sessionHash())
                    || !Objects.equals(draft.paymentId(), paymentId) || draft.charge() == null || draft.bindingHash() == null) throw required();
            return draft;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("会費返金見積を読み取れません", e);
        }
    }

    private String key(UUID id) { return "mannschaft:member-refund-quote:" + vault.hash(id.toString()); }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
