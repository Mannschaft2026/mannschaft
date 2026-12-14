package com.mannschaft.app.auth.service;

import java.time.Duration;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 支払い取引に束縛された短命な承認。 */
public class PaymentApprovalStore {
    public record Binding(String user, String session, String operation, String scope, String purchaseKey,
                          long amount, String currency, String contents, String paymentMethod) {}

    public PaymentApprovalStore(StringRedisTemplate redis, Duration lifetime) {}

    public boolean create(String id, Binding binding) { return false; }
    public boolean verify(String id, Binding binding) { return false; }
    public boolean consume(String id, Binding binding) { return false; }
}
