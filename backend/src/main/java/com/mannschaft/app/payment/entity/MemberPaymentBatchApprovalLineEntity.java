package com.mannschaft.app.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** まとめ承認の各明細を安定した決済試行IDと結び付ける。 */
@Entity
@Table(name = "member_payment_batch_approval_lines", uniqueConstraints = {
        @UniqueConstraint(name = "uk_member_payment_batch_line", columnNames = {"approval_id", "beneficiary_user_id", "payment_item_id"}),
        @UniqueConstraint(name = "uk_member_payment_batch_result", columnNames = "member_payment_id")
})
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MemberPaymentBatchApprovalLineEntity extends com.mannschaft.app.common.entity.UuidV7Entity {
    @Column(name = "line_id", nullable = false, unique = true, length = 36, columnDefinition = "CHAR(36)") private String lineId;
    @Column(name = "approval_id", nullable = false, length = 36, columnDefinition = "CHAR(36)") private String approvalId;
    @Column(name = "beneficiary_user_id", nullable = false) private Long beneficiaryUserId;
    @Column(name = "payment_item_id", nullable = false) private Long paymentItemId;
    @Column(name = "line_json", nullable = false, columnDefinition = "TEXT") private String lineJson;
    @Column(name = "member_payment_id") private Long memberPaymentId;
    @Column(name = "created_at", nullable = false, columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6)")
    private LocalDateTime createdAt;
}
