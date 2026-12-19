package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.PayerHandoverAcceptResponse;
import com.mannschaft.app.billing.api.dto.PayerHandoverRequestResponse;
import com.mannschaft.app.billing.api.dto.PayerHandoverResumeRequest;
import com.mannschaft.app.billing.api.dto.PayerHandoverResumeResponse;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * 柱③-B: 請求担当（payer）引継 API（設計書 billing_payer_handover_design.md §5.6）。
 *
 * <p><b>USER スコープの API は存在しない。</b> USER スコープ契約は契約者本人以外に payer が存在し得ないため
 * 引継の概念自体が無い（設計書 §4.2）。ドメイン層でも {@code HANDOVER_SCOPE_NOT_SUPPORTED} で拒否する。</p>
 *
 * <p><b>認可は二層</b>（設計書 §5.6・AC-11）:</p>
 * <ol>
 *   <li>HTTP 層: {@code @PreAuthorize("@billingAccessGuard.canManage(...)")} で当該スコープの ADMIN
 *       （課金管理権限を明示付与された DEPUTY_ADMIN を含む）以外を 403 で拒否する。</li>
 *   <li>ドメイン層: 書き込みトランザクション内で {@code billingOperationAuthorizer.requireCanManage(...)}
 *       が操作者行をロックしたうえで再判定する（権限剥奪との競合を直列化する）。加えて子リソース
 *       （contractId / handoverRequestId）のスコープ一致を検証し、越境は<b>404 で畳む</b>
 *       （{@code ENTITLEMENT_030}・存在オラクルを残さないため 403 ではなく 404）。</li>
 * </ol>
 *
 * <p>承諾 API のパスにスコープを含めているのは、HTTP 層の第一防衛で対象スコープの ADMIN 判定を行うため。
 * ドメイン層では引継要求が本当にそのスコープに属するかを再検証する（パス改竄による越境の封じ込め）。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@Tag(name = "課金 - 請求担当の引継", description = "柱③-B TEAM/ORG 契約の請求担当（payer）引継の申請・承諾")
@RequiredArgsConstructor
public class BillingPayerHandoverController {

    private final BillingPayerHandoverApplicationService payerHandoverApplicationService;
    private final BillingHandoverAcceptanceApprovalService acceptanceApproval;
    private final BillingHandoverRevertApprovalService revertApproval;

    // ============================================================
    // TEAM スコープ
    // ============================================================

    @PostMapping("/teams/{teamId}/billing/contracts/{contractId}/payer-handover-requests")
    @PreAuthorize("@billingAccessGuard.canManage(authentication, T(com.mannschaft.app.billing.EntitlementScopeKind).TEAM, #teamId)")
    @Operation(summary = "チーム契約の請求担当引継を申請",
            description = "旧 payer が申請する（承諾型2段の1段目）。旧契約が PAST_DUE または期末が過去の場合は拒否される。")
    public ResponseEntity<ApiResponse<PayerHandoverRequestResponse>> requestForTeam(
            @PathVariable Long teamId, @PathVariable UUID contractId) {
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        PayerHandoverRequestResponse body = payerHandoverApplicationService.request(
                EntitlementScopeKind.TEAM, teamId, contractId, operatorUserId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(body));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "退会予定の払い手から請求担当を引き継ぐ操作は、Gate状態にかかわらず到達可能でなければ課金が止まらないため")
    @PostMapping("/teams/{teamId}/billing/payer-handover-requests/{handoverRequestId}/acceptance")
    @PreAuthorize("@billingAccessGuard.canManage(authentication, T(com.mannschaft.app.billing.EntitlementScopeKind).TEAM, #teamId)")
    @Operation(summary = "チーム契約の請求担当引継を承諾",
            description = "新 payer となる他 ADMIN が承諾する（2段目）。支払い方法未登録なら REQUIRES_PAYMENT_METHOD で差し戻す。")
    public ResponseEntity<ApiResponse<PayerHandoverAcceptResponse>> acceptForTeam(
            @PathVariable Long teamId, @PathVariable UUID handoverRequestId,
            @RequestHeader(name = "X-Payment-Approval", required = false) UUID approvalId,
            HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        var approval = acceptanceApproval.authorize(EntitlementScopeKind.TEAM, teamId, handoverRequestId, actor, approvalId);
        return ResponseEntity.ok(ApiResponse.of(payerHandoverApplicationService.accept(
                EntitlementScopeKind.TEAM, teamId, handoverRequestId, actor.userId(), approval)));
    }

    // ============================================================
    // ORG スコープ
    // ============================================================

    @PostMapping("/organizations/{organizationId}/billing/contracts/{contractId}/payer-handover-requests")
    @PreAuthorize("@billingAccessGuard.canManage(authentication, T(com.mannschaft.app.billing.EntitlementScopeKind).ORG, #organizationId)")
    @Operation(summary = "組織契約の請求担当引継を申請",
            description = "旧 payer が申請する（承諾型2段の1段目）。旧契約が PAST_DUE または期末が過去の場合は拒否される。")
    public ResponseEntity<ApiResponse<PayerHandoverRequestResponse>> requestForOrganization(
            @PathVariable Long organizationId, @PathVariable UUID contractId) {
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        PayerHandoverRequestResponse body = payerHandoverApplicationService.request(
                EntitlementScopeKind.ORG, organizationId, contractId, operatorUserId);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(body));
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "退会予定の払い手から請求担当を引き継ぐ操作は、Gate状態にかかわらず到達可能でなければ課金が止まらないため")
    @PostMapping("/organizations/{organizationId}/billing/payer-handover-requests/{handoverRequestId}/acceptance")
    @PreAuthorize("@billingAccessGuard.canManage(authentication, T(com.mannschaft.app.billing.EntitlementScopeKind).ORG, #organizationId)")
    @Operation(summary = "組織契約の請求担当引継を承諾",
            description = "新 payer となる他 ADMIN が承諾する（2段目）。支払い方法未登録なら REQUIRES_PAYMENT_METHOD で差し戻す。")
    public ResponseEntity<ApiResponse<PayerHandoverAcceptResponse>> acceptForOrganization(
            @PathVariable Long organizationId, @PathVariable UUID handoverRequestId,
            @RequestHeader(name = "X-Payment-Approval", required = false) UUID approvalId,
            HttpServletRequest request) {
        PaymentApprovalActor actor = PaymentApprovalActor.require(request);
        var approval = acceptanceApproval.authorize(EntitlementScopeKind.ORG, organizationId, handoverRequestId, actor, approvalId);
        return ResponseEntity.ok(ApiResponse.of(payerHandoverApplicationService.accept(
                EntitlementScopeKind.ORG, organizationId, handoverRequestId, actor.userId(), approval)));
    }

    // ============================================================
    // 手動介入からの再開（RESUME・設計書 §3.6.2・AC-37）
    // ============================================================

    /**
     * 手動介入中の引継を再開・終端化する（{@code MANUAL_INTERVENTION} 専用の出口）。
     *
     * <p>{@code MANUAL_INTERVENTION} は非終端であり、生成列 {@code open_old_contract_id} が値を保持し続けるため、
     * <b>解消するまで同一契約への新しい引継申請はブロックされ、purge の期末解約フォールバックも発火しない</b>
     * （AC-36）。放置は「旧 payer への課金が止まらない」に直結するため、必ず人手で決着させる必要がある。</p>
     */
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "手動介入で止まった引継を再開できないと旧 payer への課金が止まらないため、Gate状態にかかわらず到達可能でなければならない")
    @PostMapping("/teams/{teamId}/billing/payer-handover-requests/{handoverRequestId}/resume")
    @PreAuthorize("@billingAccessGuard.canManage(authentication, T(com.mannschaft.app.billing.EntitlementScopeKind).TEAM, #teamId)")
    @Operation(summary = "チーム契約の請求担当引継を手動介入から再開",
            description = "MANUAL_INTERVENTION の引継を SWITCHING へ戻す（切替再試行）か FAILED で確定する。"
                    + "FAILED 確定時に旧サブスクの期末解約予約を差し戻すかは運用者が明示的に選ぶ"
                    + "（旧が既に次の期間へ更新済みの場合、差し戻しは不適切なことがある）。")
    public ResponseEntity<ApiResponse<PayerHandoverResumeResponse>> resumeForTeam(
            @PathVariable Long teamId, @PathVariable UUID handoverRequestId,
            @Valid @RequestBody PayerHandoverResumeRequest request,
            @RequestHeader(name = "X-Payment-Approval", required = false) UUID approvalId,
            HttpServletRequest servletRequest) {
        return resume(EntitlementScopeKind.TEAM, teamId, handoverRequestId, request, approvalId, servletRequest);
    }

    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "手動介入で止まった引継を再開できないと旧 payer への課金が止まらないため、Gate状態にかかわらず到達可能でなければならない")
    @PostMapping("/organizations/{organizationId}/billing/payer-handover-requests/{handoverRequestId}/resume")
    @PreAuthorize("@billingAccessGuard.canManage(authentication, T(com.mannschaft.app.billing.EntitlementScopeKind).ORG, #organizationId)")
    @Operation(summary = "組織契約の請求担当引継を手動介入から再開",
            description = "MANUAL_INTERVENTION の引継を SWITCHING へ戻す（切替再試行）か FAILED で確定する。"
                    + "FAILED 確定時に旧サブスクの期末解約予約を差し戻すかは運用者が明示的に選ぶ"
                    + "（旧が既に次の期間へ更新済みの場合、差し戻しは不適切なことがある）。")
    public ResponseEntity<ApiResponse<PayerHandoverResumeResponse>> resumeForOrganization(
            @PathVariable Long organizationId, @PathVariable UUID handoverRequestId,
            @Valid @RequestBody PayerHandoverResumeRequest request,
            @RequestHeader(name = "X-Payment-Approval", required = false) UUID approvalId,
            HttpServletRequest servletRequest) {
        return resume(EntitlementScopeKind.ORG, organizationId, handoverRequestId, request, approvalId, servletRequest);
    }

    private ResponseEntity<ApiResponse<PayerHandoverResumeResponse>> resume(EntitlementScopeKind kind, Long scopeId,
            UUID handoverId, PayerHandoverResumeRequest request, UUID approvalId, HttpServletRequest servletRequest) {
        Long operatorUserId = SecurityUtils.getCurrentUserId();
        var approval = request.target() == PayerHandoverResumeRequest.ResumeTargetValue.FAILED
                && request.revertOldCancelSchedule() && approvalId != null
                ? revertApproval.requireApproval(kind, scopeId, handoverId, PaymentApprovalActor.require(servletRequest), approvalId)
                : null;
        return ResponseEntity.ok(ApiResponse.of(payerHandoverApplicationService.resume(
                kind, scopeId, handoverId, operatorUserId, request, approval)));
    }
}
