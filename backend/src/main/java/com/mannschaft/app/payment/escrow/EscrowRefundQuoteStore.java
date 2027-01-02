package com.mannschaft.app.payment.escrow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/** 認可済み準備でだけ発行する短命の見積。金融試行とは別で、承認期限を延長しない。 */
@Service
@RequiredArgsConstructor
public class EscrowRefundQuoteStore {
    private static final Duration LIFETIME = Duration.ofMinutes(5);
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final SecretTokenVault vault = new SecretTokenVault();

    public record Draft(Long userId, String sessionHash, UUID escrowId, String transferId, String contentsHash) { }

    public void save(UUID id, PaymentApprovalActor actor, UUID escrowId, String transferId, String contentsHash) {
        try {
            String data = mapper.writeValueAsString(new Draft(actor.userId(), actor.sessionHash(), escrowId, transferId, contentsHash));
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(id), data, LIFETIME))) throw required();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("返金見積を保存できません", e);
        }
    }

    public Draft require(UUID id, PaymentApprovalActor actor, UUID escrowId) {
        if (id == null || actor == null || actor.userId() == null || actor.sessionHash() == null) throw required();
        String data = redis.opsForValue().get(key(id));
        if (data == null) throw required();
        try {
            Draft draft = mapper.readValue(data, Draft.class);
            if (!Objects.equals(draft.userId(), actor.userId()) || !Objects.equals(draft.sessionHash(), actor.sessionHash())
                    || !Objects.equals(draft.escrowId(), escrowId) || draft.contentsHash() == null) throw required();
            return draft;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("返金見積を読み取れません", e);
        }
    }

    private String key(UUID id) { return "mannschaft:escrow-refund-quote:" + vault.hash(id.toString()); }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
