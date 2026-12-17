package com.mannschaft.app.notification.credit.service;

/** 保存カードを Stripe の顧客から取り外す。 */
public interface SavedCardDetachGateway {

    void detach(String paymentMethodId, String expectedCustomerId, String idempotencyKey);
}
