package com.mannschaft.app.receipt.repository;

import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.entity.ReceiptManualRequestEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.UUID;

public interface ReceiptManualRequestRepository extends JpaRepository<ReceiptManualRequestEntity, UUID> {
    void deleteByRecipientUserId(Long recipientUserId);
    Optional<ReceiptManualRequestEntity> findByScopeTypeAndScopeIdAndRequestId(ReceiptScopeType type, Long scopeId, String requestId);
}
