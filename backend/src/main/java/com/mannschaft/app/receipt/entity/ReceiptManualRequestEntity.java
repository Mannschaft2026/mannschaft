package com.mannschaft.app.receipt.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.receipt.ReceiptScopeType;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import java.util.UUID;

@Entity
@Table(name = "receipt_manual_requests", uniqueConstraints = @UniqueConstraint(columnNames = {"scope_type", "scope_id", "request_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class ReceiptManualRequestEntity extends UuidV7Entity {
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private ReceiptScopeType scopeType;
    @Column(nullable = false) private Long scopeId;
    @Column(nullable = false, length = 36) private String requestId;
    @Column(nullable = false) private Long recipientUserId;
    @Column(nullable = false) private Long receiptId;
    @Column(nullable = false, length = 64) private String requestDigest;
}
