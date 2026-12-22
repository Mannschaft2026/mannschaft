package com.mannschaft.app.receipt.service;

import com.mannschaft.app.auth.service.UserOperationRunner;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.dto.ReceiptRecipientDefaultsResponse;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ReceiptRecipientDefaultsService {
    private final AccessControlService access;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final UserOperationRunner users;
    private final NameResolverService names;
    private final ReceiptRecipientDefaultsRepository defaults;

    public ReceiptRecipientDefaultsResponse getDefaults(ReceiptScopeType type, Long scopeId, Long actorId, Long recipientId) {
        ReceiptManageAccessGuard.requireManage(access, actorId, type, scopeId);
        return users.withActiveUser(recipientId, () -> {
            requireRecipient(type, scopeId, recipientId);
            return defaults.findByScopeTypeAndScopeIdAndRecipientUserId(type, scopeId, recipientId)
                    .map(d -> new ReceiptRecipientDefaultsResponse(d.getRecipientName(), d.getRecipientPostalCode(), d.getRecipientAddress()))
                    .orElseGet(() -> new ReceiptRecipientDefaultsResponse(names.resolveUserDisplayName(recipientId), null, null));
        });
    }

    public void requireRecipient(ReceiptScopeType type, Long scopeId, Long recipientId) {
        if (!access.isActiveUser(recipientId) || !scopeContentAccessGate.isMemberForWrite(recipientId, scopeId, type.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
