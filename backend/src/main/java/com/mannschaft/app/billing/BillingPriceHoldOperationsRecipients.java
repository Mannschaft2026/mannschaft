package com.mannschaft.app.billing;

import com.mannschaft.app.role.service.RoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** 個人契約の料金停止をプラットフォーム運営へ通知するための宛先。 */
@Component
@RequiredArgsConstructor
class BillingPriceHoldOperationsRecipients {
    private final RoleService roleService;

    List<Long> forScope(EntitlementScopeKind scopeKind) {
        if (scopeKind != EntitlementScopeKind.USER) {
            return List.of();
        }
        return roleService.getSystemAdminUserIds();
    }
}
