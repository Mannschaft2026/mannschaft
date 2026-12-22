package com.mannschaft.app.billing;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/** 契約専用のカード登録を、現セッションから再送可能な短命試行として保存する。 */
@Service
@RequiredArgsConstructor
class BillingContractCardSetupAttempts {
    private static final String PREFIX = "mannschaft:billing:contract-card-setup:";
    private static final Duration TTL = Duration.ofMinutes(15);
    private static final DefaultRedisScript<Long> RECORD = new DefaultRedisScript<>("""
            local present = redis.call('GET', KEYS[1])
            if present == ARGV[2] then return 1 end
            if present ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final SecretTokenVault vault;

    record Attempt(UUID stripeRegistrationId, String setupIntentId) { }

    Attempt reserve(PaymentApprovalActor actor, UUID contractId, String customerRef, UUID registrationId) {
        var attempt = new Attempt(UUID.randomUUID(), null);
        var fingerprint = fingerprint(actor, contractId, customerRef);
        Boolean reserved = redis.opsForValue().setIfAbsent(key(registrationId), serialize(fingerprint, attempt), TTL);
        return Boolean.TRUE.equals(reserved) ? attempt : require(actor, contractId, customerRef, registrationId);
    }

    Attempt require(PaymentApprovalActor actor, UUID contractId, String customerRef, UUID registrationId) {
        String state = redis.opsForValue().get(key(registrationId));
        if (state == null) {
            throw required();
        }
        String[] fields = state.split("\n", -1);
        if (fields.length != 3 || !vault.constantTimeEquals(fingerprint(actor, contractId, customerRef), fields[0])) {
            throw required();
        }
        return new Attempt(UUID.fromString(fields[1]), fields[2].isEmpty() ? null : fields[2]);
    }

    void recordIssued(PaymentApprovalActor actor, UUID contractId, String customerRef, UUID registrationId,
                      Attempt expected, String setupIntentId) {
        String fingerprint = fingerprint(actor, contractId, customerRef);
        var issued = new Attempt(expected.stripeRegistrationId(), setupIntentId);
        Long result = redis.execute(RECORD, List.of(key(registrationId)), serialize(fingerprint, expected),
                serialize(fingerprint, issued));
        if (!Long.valueOf(1).equals(result)) {
            throw required();
        }
    }

    private String key(UUID registrationId) {
        return PREFIX + vault.hash(registrationId.toString());
    }

    private String fingerprint(PaymentApprovalActor actor, UUID contractId, String customerRef) {
        return vault.hash(String.join("\n", actor.userId().toString(), actor.sessionHash(),
                contractId.toString(), customerRef));
    }

    private String serialize(String fingerprint, Attempt attempt) {
        return String.join("\n", fingerprint, attempt.stripeRegistrationId().toString(),
                attempt.setupIntentId() == null ? "" : attempt.setupIntentId());
    }

    private BusinessException required() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
