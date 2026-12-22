package com.mannschaft.app.receipt.repository;

import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.entity.ReceiptRecipientDefaultsEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.UUID;

public interface ReceiptRecipientDefaultsRepository extends JpaRepository<ReceiptRecipientDefaultsEntity, UUID> {
    Optional<ReceiptRecipientDefaultsEntity> findByScopeTypeAndScopeIdAndRecipientUserId(ReceiptScopeType scopeType, Long scopeId, Long recipientUserId);
    void deleteByRecipientUserId(Long recipientUserId);
}
