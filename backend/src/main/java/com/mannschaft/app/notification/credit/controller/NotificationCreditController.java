package com.mannschaft.app.notification.credit.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedByPathConfig;
import com.mannschaft.app.notification.credit.dto.NotificationCreditBalanceResponse;
import com.mannschaft.app.notification.credit.dto.NotificationCreditCheckoutRequest;
import com.mannschaft.app.notification.credit.dto.NotificationCreditCheckoutResponse;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPackageResponse;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPurchaseResponse;
import com.mannschaft.app.notification.credit.dto.NotificationCreditApprovalRequest;
import com.mannschaft.app.notification.credit.dto.NotificationCreditApprovalPasskeyRequest;
import com.mannschaft.app.notification.credit.dto.NotificationCreditApprovalEmailRequest;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.notification.credit.service.NotificationCreditApprovalService;
import com.mannschaft.app.notification.credit.service.NotificationCreditService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * F09.13 通知プリペイドクレジットコントローラー。
 *
 * <p>エンドポイント一覧:</p>
 * <ul>
 *   <li>GET  /api/v1/organizations/{orgId}/notification-credits/balance   — ADMIN以上</li>
 *   <li>GET  /api/v1/organizations/{orgId}/notification-credits/purchases  — ADMIN以上</li>
 *   <li>GET  /api/v1/notification-credits/packages                        — 認証済みユーザー</li>
 *   <li>POST /api/v1/organizations/{orgId}/notification-credits/checkout   — ADMINのみ</li>
 * </ul>
 *
 * <h3>先行リリースの閉鎖（戦役 CMP-261201-2347 陣 A3-2・マスター裁可 3）</h3>
 * <p>{@code notification} は範囲内だが、クレジットの<b>購入</b>（パッケージ一覧・Checkout）は決済（範囲外）に当たるため、
 * この 2 メソッドだけをメソッド単位の閉鎖キーで閉じる（閉鎖中は誰が叩いても 403 {@code FEATURE_GATE_001}）。
 * 閉鎖中は無料枠（組織ごと月 10,000 通）で止める運用で、残高・購入履歴（無料枠の残量表示）は閉じない。
 * メソッド単位の閉鎖は番人 {@code EarlyReleaseClosureGuardTest} (b)(h) が
 * {@code docs/features/early_release/scope-in-method-closures.txt} と照合する。
 * Checkout を閉じれば購入レコードが作られず、購入完了 Webhook（受信口も閉鎖済み）経由の領収書発行
 * （{@code PlatformReceiptIssueListener}）にも到達しない。</p>
 */
@RestController
@Tag(name = "通知クレジット", description = "F09.13 通知プリペイドクレジット管理")
@RequiredArgsConstructor
public class NotificationCreditController {

    private final NotificationCreditService creditService;
    private final NotificationCreditApprovalService approvalService;
    private final AccessControlService accessControlService;

    /**
     * 組織の通知クレジット残高を取得する（ADMIN以上）。
     *
     * @param orgId 組織ID
     * @return 残高レスポンス
     */
    @GetMapping("/api/v1/organizations/{orgId}/notification-credits/balance")
    @Operation(summary = "通知クレジット残高取得")
    public ResponseEntity<ApiResponse<NotificationCreditBalanceResponse>> getBalance(
            @PathVariable Long orgId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, orgId, "ORGANIZATION");
        NotificationCreditBalanceResponse response = creditService.getBalance(orgId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 組織の購入履歴一覧を取得する（ADMIN以上）。
     *
     * @param orgId 組織ID
     * @return 購入履歴レスポンスリスト
     */
    @GetMapping("/api/v1/organizations/{orgId}/notification-credits/purchases")
    @Operation(summary = "通知クレジット購入履歴")
    public ResponseEntity<ApiResponse<List<NotificationCreditPurchaseResponse>>> listPurchases(
            @PathVariable Long orgId) {
        Long userId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(userId, orgId, "ORGANIZATION");
        List<NotificationCreditPurchaseResponse> response = creditService.listPurchases(orgId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 販売中パッケージ一覧を取得する（認証済みユーザー）。
     *
     * @return パッケージレスポンスリスト
     */
    // SecurityConfig の anyRequest().authenticated() で認証必須。応答は販売中パッケージの
    // マスタ情報のみで、全認証済みユーザーに同一の結果を返す（利用者固有情報を含まない）。
    @AuthorizedByPathConfig("anyRequest().authenticated()")
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @GetMapping("/api/v1/notification-credits/packages")
    @Operation(summary = "通知クレジットパッケージ一覧")
    public ResponseEntity<ApiResponse<List<NotificationCreditPackageResponse>>> listPackages() {
        List<NotificationCreditPackageResponse> response = creditService.listPackages();
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 通知クレジット購入用 Checkout Session を作成する（ADMINのみ）。
     *
     * @param orgId   組織ID
     * @param request 購入リクエスト（packageId を含む）
     * @return Checkout セッション情報
     */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/checkout")
    @Operation(summary = "通知クレジット購入Checkout作成")
    public ResponseEntity<ApiResponse<NotificationCreditCheckoutResponse>> createCheckout(
            @PathVariable Long orgId,
            @Valid @RequestBody NotificationCreditCheckoutRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (!accessControlService.isAdmin(currentUserId, orgId, "ORGANIZATION")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        NotificationCreditCheckoutResponse response =
                approvalService.checkout(orgId, request.packageId(), currentUserId,
                        SecurityUtils.getCurrentSessionHash(), request.transactionId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /** 購入内容をサーバーで確定する。認可は approvalService が全段で再確認する。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/approvals/prepare")
    @Operation(summary = "通知クレジット購入の本人確認を準備する", operationId = "prepareNotificationCreditApproval")
    public ResponseEntity<ApiResponse<NotificationCreditApprovalService.Prepared>> prepareApproval(
            @PathVariable Long orgId, @Valid @RequestBody NotificationCreditCheckoutRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvalService.prepare(orgId, request.packageId(),
                SecurityUtils.getCurrentUserId(), SecurityUtils.getCurrentSessionHash(), request.savedCardId())));
    }

    /** 当該組織のADMINだけが、準備した購入のパスキー確認を開始できる。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/approvals/passkey/begin")
    @Operation(summary = "通知クレジット購入のパスキー確認開始", operationId = "beginNotificationCreditApprovalPasskey")
    public ResponseEntity<ApiResponse<WebAuthnReauthenticateBeginResponse>> beginApprovalPasskey(
            @PathVariable Long orgId, @Valid @RequestBody NotificationCreditApprovalRequest request) {
        return ResponseEntity.ok(approvalService.beginPasskey(orgId, request.packageId(),
                SecurityUtils.getCurrentUserId(), SecurityUtils.getCurrentSessionHash(), request.transactionId(),
                request.savedCardId()));
    }

    /** 当該組織のADMIN・購入内容を再検証し、DB確定後に本人確認済みにする。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/approvals/passkey/complete")
    @Operation(summary = "通知クレジット購入のパスキー確認完了", operationId = "completeNotificationCreditApprovalPasskey")
    public ResponseEntity<ApiResponse<String>> completeApprovalPasskey(
            @PathVariable Long orgId, @Valid @RequestBody NotificationCreditApprovalPasskeyRequest request) {
        approvalService.completePasskey(orgId, request.packageId(), SecurityUtils.getCurrentUserId(),
                SecurityUtils.getCurrentSessionHash(), request.transactionId(), request.assertion(), request.savedCardId());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }

    /** 宛先は認証主体の登録メールだけとし、組織ADMIN・取引内容を送信前に再検証する。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/approvals/email/send")
    @Operation(summary = "通知クレジット購入の確認コード送信", operationId = "sendNotificationCreditApprovalEmail")
    public ResponseEntity<ApiResponse<MfaEmailSendResponse>> sendApprovalEmail(
            @PathVariable Long orgId, @Valid @RequestBody NotificationCreditApprovalRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvalService.sendEmail(orgId, request.packageId(),
                SecurityUtils.getCurrentUserId(), SecurityUtils.getCurrentSessionHash(), request.transactionId(), request.savedCardId())));
    }

    /** 組織ADMIN・取引内容と現在の登録先に対してメールOTPを照合する。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @PostMapping("/api/v1/organizations/{orgId}/notification-credits/approvals/email/verify")
    @Operation(summary = "通知クレジット購入の確認コード照合", operationId = "verifyNotificationCreditApprovalEmail")
    public ResponseEntity<ApiResponse<String>> verifyApprovalEmail(
            @PathVariable Long orgId, @Valid @RequestBody NotificationCreditApprovalEmailRequest request) {
        approvalService.verifyEmail(orgId, request.packageId(), SecurityUtils.getCurrentUserId(),
                SecurityUtils.getCurrentSessionHash(), request.transactionId(), request.code(), request.savedCardId());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }
}
