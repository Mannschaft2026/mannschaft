package com.mannschaft.app.receipt.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.common.EncryptedStringConverter;
import com.mannschaft.app.receipt.ReceiptScopeType;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

@Entity
@Table(name = "receipt_recipient_defaults", uniqueConstraints = @UniqueConstraint(columnNames = {"scope_type", "scope_id", "recipient_user_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class ReceiptRecipientDefaultsEntity extends UuidV7Entity {
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private ReceiptScopeType scopeType;
    @Column(nullable = false) private Long scopeId;
    @Column(nullable = false) private Long recipientUserId;
    @Convert(converter = EncryptedStringConverter.class) @Column(nullable = false, columnDefinition = "TEXT") private String recipientName;
    @Convert(converter = EncryptedStringConverter.class) @Column(columnDefinition = "TEXT") private String recipientPostalCode;
    @Convert(converter = EncryptedStringConverter.class) @Column(columnDefinition = "TEXT") private String recipientAddress;

    public void update(String name, String postalCode, String address) {
        this.recipientName = name;
        this.recipientPostalCode = postalCode;
        this.recipientAddress = address;
    }
}
