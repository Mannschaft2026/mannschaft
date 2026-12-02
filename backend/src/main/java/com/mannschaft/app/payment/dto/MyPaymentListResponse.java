package com.mannschaft.app.payment.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.math.BigDecimal;

/**
 * 本人の支払い履歴一覧専用レスポンス。
 *
 * <p>既存の管理用 {@link MemberPaymentResponse} と同じ9項目を保ち、領収書一覧が必要とする
 * 支払い項目・スコープの表示文脈を追加する。ほかの支払い管理APIのレスポンスには使用しない。</p>
 */
@Builder(toBuilder = true)
@Getter
public class MyPaymentListResponse {

    Long id;
    Long userId;
    String userName;
    Long paymentItemId;
    String paymentMethod;
    MyPaymentListMoney money;
    MemberPaymentResponse.PaymentStatusDto statusInfo;
    MemberPaymentResponse.PaymentRefundDto refund;
    MemberPaymentResponse.PaymentAuditDto audit;
    @Schema(nullable = true, description = "項目が物理削除済みの歴史行ではnull")
    PaymentItemDisplay paymentItem;
    @Schema(nullable = true, description = "項目文脈が無い歴史行ではnull。削除済みなど名前未取得のスコープはtype/idを保持し、nameだけnullにする")
    ScopeDisplay scope;

    /** 本エンドポイント専用の支払実績金額表現（額面ではなく member_payments.amount_paid）。 */
    public record MyPaymentListMoney(BigDecimal amountPaid, String currency) {}
    public record PaymentItemDisplay(Long id, String name, String type, BigDecimal amount, String currency) {}
    public record ScopeDisplay(String type, Long id,
                               @Schema(nullable = true, description = "削除済みスコープではnull") String name) {}
}
