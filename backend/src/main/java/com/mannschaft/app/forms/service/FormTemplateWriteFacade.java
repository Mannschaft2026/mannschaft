package com.mannschaft.app.forms.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.forms.FormScopes;
import com.mannschaft.app.forms.dto.CreateFormTemplateRequest;
import com.mannschaft.app.forms.dto.FormTemplateResponse;
import com.mannschaft.app.forms.dto.UpdateFormTemplateRequest;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** フォーム管理の認可と生存照会を業務取引の外で行う。 */
@Service
@RequiredArgsConstructor
public class FormTemplateWriteFacade {

    private final AccessControlService accessControlService;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final FormTemplateService templates;
    private final FormTemplateWriteTransaction transaction;

    public FormTemplateResponse createTemplate(
            String scopeType, Long scopeId, Long userId, CreateFormTemplateRequest request) {
        var scope = authorize(scopeType, scopeId, userId);
        return transaction.write(scope, () -> templates.createTemplateAfterAuthorization(scopeType, scopeId, userId, request));
    }

    public FormTemplateResponse updateTemplate(
            String scopeType, Long scopeId, Long userId, Long templateId, UpdateFormTemplateRequest request) {
        var scope = authorize(scopeType, scopeId, userId);
        return transaction.writeReadCommitted(scope,
                () -> templates.updateTemplateAfterAuthorization(scopeType, scopeId, templateId, request));
    }

    public FormTemplateResponse publishTemplate(String scopeType, Long scopeId, Long userId, Long templateId) {
        var scope = authorize(scopeType, scopeId, userId);
        return transaction.writeReadCommitted(scope,
                () -> templates.publishTemplateAfterAuthorization(scopeType, scopeId, templateId));
    }

    public FormTemplateResponse closeTemplate(String scopeType, Long scopeId, Long userId, Long templateId) {
        var scope = authorize(scopeType, scopeId, userId);
        return transaction.write(scope, () -> templates.closeTemplateAfterAuthorization(scopeType, scopeId, templateId));
    }

    public FormTemplateResponse duplicateTemplate(String scopeType, Long scopeId, Long templateId, Long userId) {
        var scope = authorize(scopeType, scopeId, userId);
        return transaction.write(scope,
                () -> templates.duplicateTemplateAfterAuthorization(scopeType, scopeId, templateId, userId));
    }

    public void deleteTemplate(String scopeType, Long scopeId, Long userId, Long templateId) {
        var scope = authorize(scopeType, scopeId, userId);
        transaction.delete(scope, () -> templates.deleteTemplateAfterAuthorization(scopeType, scopeId, templateId));
    }

    private ExpectedGeneration authorize(String scopeType, Long scopeId, Long userId) {
        String canonical = FormScopes.canonical(scopeType);
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(canonical);
        long generation = locks.readGeneration(kind, scopeId);
        accessControlService.checkAdminOrAbove(userId, scopeId, canonical);
        var parent = switch (kind) {
            case TEAM -> teams.readCommittedState(scopeId);
            case ORGANIZATION -> organizations.readCommittedState(scopeId);
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return new ExpectedGeneration(kind, scopeId, generation, CommonErrorCode.COMMON_002);
    }
}
