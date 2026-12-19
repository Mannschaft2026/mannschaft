package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingPlanChangeCancellationService;
import com.mannschaft.app.billing.BillingPlanChangeCancellationStatus;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.api.dto.BillingCancelRequest;
import com.mannschaft.app.billing.api.dto.BillingPlanChangeCancellationResponse;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** 現在の契約管理者による、未確定アップグレードだけの取消入口。 */
@RestController
@RequestMapping("/api/v1/me/billing/contracts")
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RequiredArgsConstructor
public class BillingPlanChangeCancelController {
    private final BillingPlanChangeCancellationService cancellationService;
    private final BillingDurableIdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    /** 現行認可を先に行い、同じ operation と保存済み HTTP 応答へ再送を収束させる。 */
    @PostMapping("/{contractId}/changes/{changeId}/cancel")
    @PreAuthorize("isAuthenticated()")
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "既存契約の未確定変更をGate状態にかかわらず取り消せるようにするため")
    @Operation(operationId = "cancelPendingBillingPlanChange", summary = "未確定の上位プラン変更を取り消す")
    public ResponseEntity<ApiResponse<BillingPlanChangeCancellationResponse>> cancel(
            @PathVariable UUID contractId, @PathVariable UUID changeId,
            @Valid @RequestBody BillingCancelRequest request,
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 36) String key) {
        long actorId = SecurityUtils.getCurrentUserId();
        cancellationService.authorize(actorId, contractId, changeId);
        String path = "/api/v1/me/billing/contracts/" + contractId + "/changes/" + changeId + "/cancel";
        String hash = hash(String.join("\n", String.valueOf(actorId), "POST", path, json(request)));
        String owner = UUID.randomUUID().toString();
        BillingIdempotencyDecision decision = idempotencyService.begin(actorId, "POST", path, key, hash, owner);
        if (decision.kind() == BillingIdempotencyDecisionKind.PROCESSING) {
            throw new BillingIdempotencyProcessingException(decision.retryAfterSeconds());
        }
        if (decision.kind() == BillingIdempotencyDecisionKind.REPLAY) {
            return replay(decision);
        }
        BillingPlanChangeCancellationResponse result;
        try {
            result = cancellationService.cancel(actorId, contractId, changeId, request.version(), hash);
            if (result.status() == BillingPlanChangeCancellationStatus.PAID) {
                throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
            }
        } catch (RuntimeException e) {
            idempotencyService.fail(decision.id(), owner);
            throw e;
        }
        HttpStatus status = HttpStatus.ACCEPTED;
        ApiResponse<BillingPlanChangeCancellationResponse> envelope = ApiResponse.of(result);
        idempotencyService.complete(decision.id(), owner, status.value(), json(envelope));
        return ResponseEntity.status(status).body(envelope);
    }

    private ResponseEntity<ApiResponse<BillingPlanChangeCancellationResponse>> replay(
            BillingIdempotencyDecision decision) {
        if (decision.responseJson() == null || decision.responseStatus() == null) {
            throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
        }
        try {
            var data = objectMapper.readTree(decision.responseJson()).get("data");
            if (data == null) {
                throw new BusinessException(EntitlementErrorCode.CHANGE_CONFLICT);
            }
            return ResponseEntity.status(decision.responseStatus()).body(ApiResponse.of(
                    objectMapper.treeToValue(data, BillingPlanChangeCancellationResponse.class)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("取消の冪等応答を復元できません", e);
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("取消の応答を直列化できません", e);
        }
    }

    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 が利用できません", e);
        }
    }
}
