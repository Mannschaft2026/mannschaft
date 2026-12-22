package com.mannschaft.app.notification.credit.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.Evidence;
import com.mannschaft.app.notification.credit.entity.SavedCardLifecycle.Ownership;
import com.mannschaft.app.notification.credit.service.NotificationCreditSavedCardService;
import com.mannschaft.app.notification.credit.service.NotificationCreditSavedCardService.Card;
import com.mannschaft.app.notification.credit.service.NotificationCreditSavedCardService.Setup;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "通知クレジット保存カード")
@RestController
@RequestMapping("/api/v1/organizations/{orgId}/notification-credits/saved-cards")
@RequiredArgsConstructor
public class NotificationCreditSavedCardController {
    private final NotificationCreditSavedCardService cards;

    public record SetupRequest(@NotNull Ownership ownership, @AssertTrue boolean acceptedConsent) {}
    /**
     * @param organizationContractHolder 法人が契約主体で、カードに個人名義人が指定されていないという確認
     */
    public record ConfirmationRequest(@NotNull Evidence evidence, @AssertTrue boolean delegated,
                                      @AssertTrue boolean uniquelyMatched, @AssertTrue boolean organizationContractHolder,
                                      @AssertTrue boolean noIndividualRestriction,
                                      @AssertTrue boolean successorUseApproved) {}

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @GetMapping
    @Operation(summary = "通知クレジットの保存カード一覧", operationId = "listNotificationCreditSavedCards")
    public ResponseEntity<ApiResponse<List<Card>>> list(@PathVariable Long orgId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(cards.list(orgId, SecurityUtils.getCurrentUserId())));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/setups")
    @Operation(summary = "通知クレジット用カードの保存登録開始", operationId = "startNotificationCreditSavedCard")
    public ResponseEntity<ApiResponse<Setup>> start(@PathVariable Long orgId, @Valid @RequestBody SetupRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(
                cards.start(orgId, SecurityUtils.getCurrentUserId(), request.ownership(), request.acceptedConsent())));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/setups/{setupId}/complete")
    @Operation(summary = "通知クレジット用カードの保存登録完了", operationId = "completeNotificationCreditSavedCard")
    public ResponseEntity<ApiResponse<Card>> complete(@PathVariable Long orgId, @PathVariable UUID setupId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(cards.complete(orgId, SecurityUtils.getCurrentUserId(), setupId)));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/{cardId}/confirm")
    @Operation(summary = "法人カードの組織での継続利用を確認", operationId = "confirmNotificationCreditOrganizationCard")
    public ResponseEntity<ApiResponse<Card>> confirm(@PathVariable Long orgId, @PathVariable UUID cardId,
                                                      @Valid @RequestBody ConfirmationRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(cards.confirmOrganizationCard(orgId, SecurityUtils.getCurrentUserId(),
                        cardId, request.evidence(), request.delegated(), request.uniquelyMatched(),
                        request.organizationContractHolder(), request.noIndividualRestriction(),
                        request.successorUseApproved())));
    }

    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @DeleteMapping("/{cardId}")
    @Operation(summary = "通知クレジット用保存カードの削除または法人継続確認の取消", operationId = "revokeNotificationCreditSavedCard")
    public ResponseEntity<Void> revoke(@PathVariable Long orgId, @PathVariable UUID cardId) {
        cards.revoke(orgId, SecurityUtils.getCurrentUserId(), cardId);
        return ResponseEntity.noContent().build();
    }
}
