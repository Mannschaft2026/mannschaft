package com.mannschaft.app.payment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.dto.BulkCheckoutResultItem;
import com.mannschaft.app.payment.service.MemberPaymentBatchApprovalService;
import com.mannschaft.app.payment.service.MemberPaymentBatchCheckoutService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.BulkCheckoutResponse;
import com.mannschaft.app.payment.dto.PayableDuesResponse;
import com.mannschaft.app.payment.service.PayableDuesService;
import com.mannschaft.app.payment.service.PaymentItemAccessFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * F08.9 P2: 後見まとめ払いコントローラー（払い手分離・複数受益者の一括決済・設計書 02_api_design §1.2）。
 *
 * <p>払い手（保護者・本人＝認証ユーザー）が「本人＋後見下の子」の未払い会費を一覧し、選択分をまとめて決済する。
 * 払い手は常に {@link SecurityUtils#getCurrentUserId()} で確定し、受益者への権原はサービス層
 * {@code PaymentAuthorizationService.authorizePayment} が毎回実行時評価する（二重防御・IDOR 防止）。</p>
 *
 * <p>認可: {@code /api/v1/me/**} は SecurityConfig の {@code anyRequest().authenticated()}（deny-by-default）で
 * 認証必須。未認証は {@link SecurityUtils#getCurrentUserId()} が 401 を投げる。</p>
 *
 * <p>エンドポイント数: 2（GET payable-dues / POST payable-dues/bulk-checkout）</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me")
@Tag(name = "後見まとめ払い", description = "F08.9 P2 払い手分離・複数受益者の一括決済")
@RequiredArgsConstructor
public class PayableDuesController {

    private final PayableDuesService payableDuesService;
    private final PaymentItemAccessFacade paymentItemAccessFacade;
    private final MemberPaymentBatchCheckoutService batchCheckout;

    /**
     * 払える未払い会費一覧（本人＋後見下の子）を取得する。
     */
    @SelfScopedEndpoint("払い手は SecurityUtils.getCurrentUserId() 固定で、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い（getPayableDues メソッド本体）")
    @GetMapping("/payable-dues")
    @Operation(summary = "払える未払い会費一覧（後見まとめ払い）")
    public ResponseEntity<ApiResponse<PayableDuesResponse>> getPayableDues() {
        PayableDuesResponse response =
                payableDuesService.getPayableDues(SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 選択した複数会費をまとめて決済起票する（部分成功）。
     *
     * <p><b>認可の所在</b>: 払い手は {@link SecurityUtils#getCurrentUserId()} 固定。ボディの
     * {@code beneficiaryUserId} に対する権原は、明細ごとに
     * {@code MemberPaymentService.createConnectCheckout}
     * （{@code payment/service/MemberPaymentService.java:392}）が
     * {@code PaymentAuthorizationService.authorizePayment}
     * （{@code payment/service/PaymentAuthorizationService.java:97}）で毎回実行時評価する
     * （{@code PayableDuesService.processOneItem}・{@code payment/service/PayableDuesService.java:242} 経由）。
     * 権原が成立しない場合は項目の存否を問わず全明細を {@code skipReason="NOT_AUTHORIZED"}、権原が成立した上で
     * <b>項目が不在、または受益者が項目のスコープに所属していない明細</b>
     * （CMP-261202-0850・{@code PaymentItemAccessFacade.bulkCheckout}）は不在と同一の
     * {@code skipReason="ITEM_NOT_FOUND"} として結果に記録するだけで、
     * <b>Connect への課金起票も member_payments の INSERT も一切行わない</b>
     * （権原検証は起票・外部課金より前に位置する）。</p>
     */
    @AuthorizedInService
    @PostMapping("/payable-dues/bulk-checkout")
    @Operation(summary = "後見まとめ払い 一括チェックアウト")
    public ResponseEntity<ApiResponse<BulkCheckoutResponse>> bulkCheckout(
            @Valid @RequestBody BulkCheckoutRequest req, HttpServletRequest servletRequest) {
        if (req.approvalId() == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        var actor = PaymentApprovalActor.require(servletRequest);
        var selected = req.paymentItemIds().stream().map(id ->
                new MemberPaymentBatchApprovalService.Selection(req.beneficiaryUserId(), id)).toList();
        var cart = new MemberPaymentBatchApprovalService.Request(selected, req.approvalId(), null, null);
        var opened = batchCheckout.open(cart, actor);
        var results = new ArrayList<BulkCheckoutResultItem>();
        for (var line : opened.lines()) {
            if (line.memberPaymentId() != null) {
                results.add(BulkCheckoutResultItem.checkedOut(line.paymentItemId()));
                continue;
            }
            try {
                batchCheckout.checkoutLine(cart, line.lineId(), actor);
                results.add(BulkCheckoutResultItem.checkedOut(line.paymentItemId()));
            } catch (BusinessException ex) {
                String reason = ex.getErrorCode() == MembershipBillingErrorCode.MEMBERSHIP_ALREADY_PAID ? "ALREADY_PAID"
                        : ex.getErrorCode() == MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED ? "NOT_AUTHORIZED"
                        : ex.getErrorCode() == ConnectPaymentErrorCode.ONBOARDING_NOT_READY ? "CONNECT_NOT_READY" : "ERROR";
                results.add(BulkCheckoutResultItem.skipped(line.paymentItemId(), reason));
            }
        }
        // 既存APIは呼び出し順で結果を返す。
        var byId = results.stream().collect(java.util.stream.Collectors.toMap(BulkCheckoutResultItem::paymentItemId, r -> r));
        return ResponseEntity.ok(ApiResponse.of(new BulkCheckoutResponse(req.paymentItemIds().stream().map(byId::get).toList())));
    }
}
