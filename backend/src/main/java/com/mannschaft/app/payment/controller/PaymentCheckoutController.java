package com.mannschaft.app.payment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.payment.service.MemberPaymentApprovalService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.dto.ConnectCheckoutStatusResponse;
import com.mannschaft.app.payment.dto.MembershipCheckoutRequest;
import com.mannschaft.app.payment.dto.PaymentItemResponse;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.PaymentItemAccessFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;


/**
 * 会費 Connect 即時チェックアウトコントローラー（F08.9 P1 Wave5）。
 *
 * <p>設計書 F08.9 02 §1.1 に基づき、払い手分離＋Connect Destination PaymentIntent 即時 charge を提供する。
 * 既存の素 Checkout（Stripe Checkout Session リダイレクト・{@link com.mannschaft.app.payment.service.MemberPaymentService#createCheckout}）
 * は Service 層に保持したまま、本 Controller は会費の新規決済を Connect 即時フローへ配線する。</p>
 *
 * <h3>共存/置換の判断根拠</h3>
 * <ul>
 *   <li>旧 Controller（F08.2 素 Checkout）はボディなしの {@code POST /checkout} だった。</li>
 *   <li>新 Controller（F08.9 Connect Checkout）は {@code beneficiaryUserId} を含む {@code @RequestBody} を必要とする。</li>
 *   <li>同一パス {@code POST /api/v1/payment-items/{itemId}/checkout} に新仕様を配置し、旧 Service メソッドは
 *       将来の廃止まで保持（最小破壊）。FE が旧エンドポイントを呼んでいた場合はリクエストボディを追加する改修が必要。</li>
 * </ul>
 *
 * <h3>認可方針</h3>
 * <ul>
 *   <li>ログイン必須：未認証の場合は {@code SecurityUtils.getCurrentUserId()} が {@code CommonErrorCode.COMMON_000} を投げる。</li>
 *   <li>受益者への権原はサービス層 {@code PaymentAuthorizationService.authorizePayment}（{@code manualRecordByAdmin=false}）が
 *       最終防衛する（二重防御）。P1 では SELF のみ通過。</li>
 * </ul>
 *
 * <p>エンドポイント数: 2（GET 支払い項目取得（Issue #2657） / POST checkout）</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/payment-items/{itemId}")
@Tag(name = "会費 Connect チェックアウト", description = "F08.9 P1 払い手分離・Connect 即時 charge")
@RequiredArgsConstructor
public class PaymentCheckoutController {

    private final MemberPaymentService memberPaymentService;
    private final PaymentItemAccessFacade paymentItemAccessFacade;
    private final MemberPaymentApprovalService approvalService;
    private final PaymentApprovalRateLimit approvalRateLimit;

    public record ApprovalRequest(@NotNull Long beneficiaryUserId, UUID transactionId,
                                  WebAuthnReauthenticateCompleteRequest assertion, String code) { }

    private PaymentApprovalActor limitedActor(HttpServletRequest request) {
        var actor = PaymentApprovalActor.require(request);
        approvalRateLimit.check(request, actor);
        return actor;
    }

    @AuthorizedInService
    @PostMapping("/checkout/approvals/prepare")
    @Operation(operationId = "prepareMemberFeeApproval")
    public ResponseEntity<?> prepareApproval(@PathVariable Long itemId, @Valid @RequestBody ApprovalRequest body,
                                              HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvalService.prepare(itemId, body.beneficiaryUserId(), limitedActor(request))));
    }

    @AuthorizedInService
    @PostMapping("/checkout/approvals/passkey/begin")
    @Operation(operationId = "beginMemberFeeApprovalPasskey")
    public ResponseEntity<?> beginApproval(@PathVariable Long itemId, @Valid @RequestBody ApprovalRequest body,
                                            HttpServletRequest request) {
        return ResponseEntity.ok(approvalService.begin(itemId, body.beneficiaryUserId(), limitedActor(request), body.transactionId()));
    }

    @AuthorizedInService
    @PostMapping("/checkout/approvals/passkey/complete")
    @Operation(operationId = "completeMemberFeeApprovalPasskey")
    public ResponseEntity<?> completeApproval(@PathVariable Long itemId, @Valid @RequestBody ApprovalRequest body,
                                               HttpServletRequest request) {
        var actor = limitedActor(request);
        if (body.assertion() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvalService.complete(itemId, body.beneficiaryUserId(), actor, body.transactionId(), body.assertion());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }

    @AuthorizedInService
    @PostMapping("/checkout/approvals/email/send")
    @Operation(operationId = "sendMemberFeeApprovalEmailCode")
    public ResponseEntity<?> sendApprovalEmail(@PathVariable Long itemId, @Valid @RequestBody ApprovalRequest body,
                                                HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.of(approvalService.sendEmail(itemId, body.beneficiaryUserId(),
                limitedActor(request), body.transactionId())));
    }

    @AuthorizedInService
    @PostMapping("/checkout/approvals/email/verify")
    @Operation(operationId = "verifyMemberFeeApprovalEmailCode")
    public ResponseEntity<?> verifyApprovalEmail(@PathVariable Long itemId, @Valid @RequestBody ApprovalRequest body,
                                                  HttpServletRequest request) {
        var actor = limitedActor(request);
        if (body.code() == null || body.code().isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        approvalService.verifyEmail(itemId, body.beneficiaryUserId(), actor, body.transactionId(), body.code());
        return ResponseEntity.ok(ApiResponse.of("success"));
    }

    /**
     * 支払い項目を ID で取得する（Issue #2657: TERM 型の有効期間表示等・加入ページ用）。
     *
     * <p><b>認可方針</b>（CMP-261202-0850）: 許可されるのは、管理者、または「項目のスコープに所属する受益者」である本人、
     * あるいは所属の子を持つ承認済み保護者。判定は {@code PaymentItemAccessFacade#getPaymentItem}
     * （{@code ScopeConcealingAccessGate#requireOrConceal}）が行い、非所属・他テナント・不在はいずれも
     * 同一の 404 {@code PAYMENT_001} に畳む（存在オラクルを作らない・403 にしない）。</p>
     *
     * @param itemId 支払い項目 ID
     * @return 200 OK + {@link PaymentItemResponse}
     */
    @GetMapping
    @Operation(summary = "支払い項目取得（Issue #2657）")
    public ResponseEntity<ApiResponse<PaymentItemResponse>> getPaymentItem(@PathVariable Long itemId) {
        Long userId = SecurityUtils.getCurrentUserId();
        PaymentItemResponse response = paymentItemAccessFacade.getPaymentItem(itemId, userId);
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 会費を払い手分離＋Connect 即時 charge でチェックアウトする（設計書 02 §1.1）。
     *
     * <p>払い手（{@code payerUserId}）は {@code SecurityUtils.getCurrentUserId()} で確定する。
     * 後見切替セッション中（{@code X-Proxy-For-User-Id} 付き）でも払い手はログインユーザーのまま。</p>
     *
     * <p><b>認可の所在（2 段・CMP-261202-0850）</b>: ① ボディの {@code beneficiaryUserId} に対する払い手の権原は
     * {@code PaymentItemAccessFacade.createConnectCheckout} と委譲先の
     * {@code MemberPaymentService.createConnectCheckout} が
     * {@code PaymentAuthorizationService.authorizePayment} で毎回実行時評価する。
     * SELF / 承認済み保護者 / 有効な代理払い grant のいずれも成立しなければ
     * {@code MEMBERSHIP_PAYER_NOT_AUTHORIZED}（403）。② 権原の成立後、受益者が<b>項目のスコープに所属している</b>こと
     * （{@code PaymentBeneficiaryEligibilityGate}）を検証し、非所属・他テナント・純 SUPPORTER（会員のみ ON）・退会済みは
     * 不在と同一の 404 {@code PAYMENT_001}。<b>①②とも重複判定・Connect 口座解決・
     * PaymentIntent 作成・member_payments 起票のすべてより前</b>にあり、拒否された要求では
     * 課金も起票も発生しない（支払い済みかどうかも非所属者に漏らさない）。</p>
     *
     * <p>冪等性：{@code Idempotency-Key} ヘッダは必須。空白値も受け付けず、
     * 同じ業務要求を再送する場合は必ず同じ値を送る。</p>
     *
     * @param itemId             支払い対象の会費項目 ID
     * @param idempotencyKeyHeader {@code Idempotency-Key} ヘッダ（必須）
     * @param request            受益者 ID
     * @return 201 Created + {@link ConnectCheckoutResponse}（clientSecret / memberPaymentId / escrowTransactionId）
     */
    @AuthorizedInService
    @PostMapping("/checkout")
    @Operation(summary = "会費 Connect 即時チェックアウト（F08.9 P1）")
    public ResponseEntity<ApiResponse<ConnectCheckoutResponse>> createConnectCheckout(
            @PathVariable Long itemId,
            @RequestHeader("Idempotency-Key") @jakarta.validation.constraints.NotBlank String idempotencyKeyHeader,
            @Valid @RequestBody MembershipCheckoutRequest request, HttpServletRequest servletRequest) {

        String idempotencyKey = idempotencyKeyHeader.trim();
        if (idempotencyKey.isEmpty() || idempotencyKey.length() > 255) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key は空白にできません");
        }

        var actor = PaymentApprovalActor.require(servletRequest);
        if (request.getApprovalId() == null) {
            paymentItemAccessFacade.requirePurchasable(itemId, request.getBeneficiaryUserId(), actor.userId());
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        ConnectCheckoutResponse response = approvalService.checkout(itemId, request.getBeneficiaryUserId(),
                actor, request.getApprovalId(), idempotencyKey);

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    @AuthorizedInService
    @GetMapping("/checkout/{memberPaymentId}")
    @Operation(summary = "会費 Connect チェックアウト状態取得")
    public ResponseEntity<ApiResponse<ConnectCheckoutStatusResponse>> getConnectCheckoutStatus(
            @PathVariable Long itemId, @PathVariable Long memberPaymentId) {
        ConnectCheckoutStatusResponse response = memberPaymentService.getConnectCheckoutStatus(
                itemId, memberPaymentId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }
}
