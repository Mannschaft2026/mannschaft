package com.mannschaft.app.payment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.payment.dto.MemberPaymentResponse;
import com.mannschaft.app.payment.dto.PaymentRequirementResponse;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.PaymentRequirementService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;

/**
 * 自分の支払いコントローラー。ログインユーザー自身の支払い状況・未払い要件を提供する。
 * <p>
 * エンドポイント数: 3（GET me/payments, GET me/payment-requirements, GET me/subscriptions [Phase4]）
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/me")
@Tag(name = "自分の支払い", description = "F08.2 自分の支払い状況・未払い要件")
@RequiredArgsConstructor
public class MyPaymentController {

    private final MemberPaymentService memberPaymentService;
    private final PaymentRequirementService paymentRequirementService;


    /**
     * 自分の支払い状況一覧を取得する。
     */
    @SelfScopedEndpoint("スコープは SecurityUtils.getCurrentUserId() 固定で、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い（listMyPayments メソッド本体）")
    @GetMapping("/payments")
    @Operation(summary = "自分の支払い状況一覧")
    public ResponseEntity<PagedResponse<MemberPaymentResponse>> listMyPayments(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<MemberPaymentResponse> result = memberPaymentService.listMyPayments(
                SecurityUtils.getCurrentUserId(), PageRequest.of(page, Math.min(size, 100)));
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    /**
     * 自分に課されている未払い項目一覧を取得する。
     */
    @SelfScopedEndpoint("スコープは SecurityUtils.getCurrentUserId() 固定で、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い（getPaymentRequirements メソッド本体）")
    @GetMapping("/payment-requirements")
    @Operation(summary = "未払い項目一覧")
    public ResponseEntity<ApiResponse<List<PaymentRequirementResponse>>> getPaymentRequirements() {
        List<PaymentRequirementResponse> requirements =
                paymentRequirementService.getPaymentRequirements(SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(requirements));
    }

    /**
     * 自分の有効サブスクリプション一覧を取得する（Phase 4）。
     */
    @SelfScopedEndpoint("スコープは SecurityUtils.getCurrentUserId() 固定で、"
            + "リクエストに他ユーザーの識別子を指定する項目が無い（listMySubscriptions メソッド本体）")
    @GetMapping("/subscriptions")
    @Operation(summary = "自分のサブスクリプション一覧（Phase 4）")
    // F10.9 第2回検分: 決済（サブスクリプション）の情報で、中身の型が見えないため、代理閲覧中は拒否する（SUPPORT_ACCESS_004）
    @SupportAccessDenied
    public ResponseEntity<ApiResponse<List<Object>>> listMySubscriptions() {
        // Phase 4 実装予定
        return ResponseEntity.ok(ApiResponse.of(List.of()));
    }
}
