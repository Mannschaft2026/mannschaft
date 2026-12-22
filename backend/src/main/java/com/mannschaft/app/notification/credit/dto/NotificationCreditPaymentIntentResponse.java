package com.mannschaft.app.notification.credit.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record NotificationCreditPaymentIntentResponse(Long purchaseId, Status status, String clientSecret) {
    public enum Status {
        REQUIRES_ACTION,
        PROCESSING,
        SUCCEEDED,
        REQUIRES_PAYMENT_METHOD,
        CANCELED;

        @JsonValue
        public String stripeValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    @Override
    public String toString() {
        return "NotificationCreditPaymentIntentResponse[purchaseId=" + purchaseId + ", status=" + status + "]";
    }
}
