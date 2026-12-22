package com.mannschaft.app.receipt.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.receipt.ReceiptErrorCode;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.dto.ManualIssueReceiptRequest;
import com.mannschaft.app.receipt.dto.ReceiptResponse;
import com.mannschaft.app.receipt.entity.ReceiptManualRequestEntity;
import com.mannschaft.app.receipt.entity.ReceiptRecipientDefaultsEntity;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.receipt.repository.ReceiptManualRequestRepository;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ReceiptManualIssueTransaction {
    private final ReceiptIssuerSettingsRepository issuerSettings;
    private final ReceiptManualRequestRepository requests;
    private final ReceiptRecipientDefaultsRepository defaults;
    private final ReceiptService receipts;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ReceiptResponse issue(ReceiptScopeType type, Long scopeId, Long actorId,
                                 ManualIssueReceiptRequest request, String name, String digest) {
        var settings = issuerSettings.findByScopeTypeAndScopeIdForUpdate(type, scopeId)
                .orElseThrow(() -> new BusinessException(ReceiptErrorCode.ISSUER_SETTINGS_NOT_CONFIGURED));
        var previous = requests.findByScopeTypeAndScopeIdAndRequestId(type, scopeId, request.requestId().toString());
        if (previous.isPresent()) {
            if (!previous.get().getRecipientUserId().equals(request.recipientUserId())
                    || !previous.get().getRequestDigest().equals(digest)) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            return receipts.getReceipt(type, scopeId, previous.get().getReceiptId());
        }
        ReceiptResponse response = receipts.createManualReceipt(type, scopeId, actorId, request, name, settings);
        var value = defaults.findByScopeTypeAndScopeIdAndRecipientUserId(type, scopeId, request.recipientUserId())
                .orElseGet(() -> ReceiptRecipientDefaultsEntity.builder().scopeType(type).scopeId(scopeId)
                        .recipientUserId(request.recipientUserId()).build());
        value.update(response.getRecipientName(), request.recipientPostalCode(), request.recipientAddress());
        defaults.save(value);
        requests.save(ReceiptManualRequestEntity.builder().scopeType(type).scopeId(scopeId)
                .requestId(request.requestId().toString()).recipientUserId(request.recipientUserId())
                .receiptId(response.getId()).requestDigest(digest).build());
        return response;
    }
}
