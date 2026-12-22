package com.mannschaft.app.notification.credit.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentRequest;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentResponse;
import com.mannschaft.app.notification.credit.service.NotificationCreditPaymentIntents;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@Tag(name = "通知クレジット", description = "F09.13 通知プリペイドクレジット管理")
public class NotificationCreditPaymentIntentController {
    private final NotificationCreditPaymentIntents payments;

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @GetMapping("/api/v1/organizations/{orgId}/notification-credits/payment-intents/configuration")
    @Operation(summary = "通知クレジットの決済画面を確認", operationId = "getNotificationCreditPaymentConfiguration")
    public ApiResponse<NotificationCreditPaymentIntents.Configuration> getConfiguration(@PathVariable Long orgId) {
        return ApiResponse.of(payments.configuration(orgId, SecurityUtils.getCurrentUserId()));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/payment-intents")
    @Operation(summary = "本人確認済みの通知クレジット購入を開始", operationId = "startNotificationCreditPayment")
    public ResponseEntity<ApiResponse<NotificationCreditPaymentIntentResponse>> start(
            @PathVariable Long orgId, @Valid @RequestBody NotificationCreditPaymentIntentRequest request) {
        var result = payments.start(orgId, SecurityUtils.getCurrentUserId(), SecurityUtils.getCurrentSessionHash(), request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(result));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/payment-intents/{purchaseId}/confirm")
    @Operation(summary = "カードの追加認証後に通知クレジット購入を再確認", operationId = "confirmNotificationCreditPayment")
    public ResponseEntity<ApiResponse<NotificationCreditPaymentIntentResponse>> confirm(
            @PathVariable Long orgId, @PathVariable Long purchaseId) {
        var result = payments.confirm(orgId, SecurityUtils.getCurrentUserId(), SecurityUtils.getCurrentSessionHash(),
                purchaseId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(result));
    }
}
