package com.mannschaft.app.receipt.service;

import com.mannschaft.app.auth.service.UserOperationRunner;
import com.mannschaft.app.common.NameResolverService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.dto.ManualIssueReceiptRequest;
import com.mannschaft.app.receipt.dto.ReceiptResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ReceiptManualIssueService {
    private final AccessControlService access;
    private final UserOperationRunner users;
    private final NameResolverService names;
    private final ObjectMapper objectMapper;
    private final EncryptionService encryption;
    private final ReceiptRecipientDefaultsService eligibility;
    private final ReceiptManualIssueTransaction transaction;

    public ReceiptResponse issue(ReceiptScopeType type, Long scopeId, Long actorId, ManualIssueReceiptRequest request) {
        ReceiptManageAccessGuard.requireManage(access, actorId, type, scopeId);
        return users.withActiveUser(request.recipientUserId(), () -> {
            eligibility.requireRecipient(type, scopeId, request.recipientUserId());
            String name = request.recipientName();
            if (name == null || name.isBlank()) name = names.resolveUserDisplayName(request.recipientUserId());
            return transaction.issue(type, scopeId, actorId, request, name, digest(request));
        });
    }

    private String digest(ManualIssueReceiptRequest request) {
        try {
            return encryption.hmac("receipt-manual-request:v1:" + objectMapper.writeValueAsString(request));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("発行要求の照合値を生成できません", e);
        }
    }
}
