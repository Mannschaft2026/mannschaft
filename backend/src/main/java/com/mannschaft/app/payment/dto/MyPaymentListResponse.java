package com.mannschaft.app.payment.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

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
    MyPaymentListStatusInfo statusInfo;
    MyPaymentListRefundInfo refund;
    MyPaymentListAuditInfo audit;
    @Schema(nullable = true, description = "項目が物理削除済みの歴史行ではnull")
    PaymentItemDisplay paymentItem;
    @Schema(nullable = true, description = "項目またはスコープが物理削除済みの歴史行ではnull")
    ScopeDisplay scope;

    /** 本エンドポイント専用の支払実績金額表現（額面ではなく member_payments.amount_paid）。 */
    public record MyPaymentListMoney(BigDecimal amountPaid, String currency) {}
    public record MyPaymentListStatusInfo(String status, LocalDate validFrom, LocalDate validUntil, LocalDateTime paidAt) {}
    public record MyPaymentListRefundInfo(String stripeRefundId, String stripeReceiptUrl, LocalDateTime refundedAt) {}
    public record MyPaymentListAuditInfo(String note, LocalDateTime createdAt, LocalDateTime updatedAt) {}
    public record PaymentItemDisplay(Long id, String name, String type, BigDecimal amount, String currency) {}
    public record ScopeDisplay(String type, Long id,
                               @Schema(nullable = true, description = "削除済みスコープではnull") String name) {}
}
