package com.mannschaft.app.payment.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Size;

/** 発行済みSetupIntentを指定する。既定にするPaymentMethodはStripeから取得する。 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PaymentMethodConfirmRequest(@Size(max = 100) String setupIntentId) {}
