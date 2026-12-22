package com.mannschaft.app.role.api;

import com.mannschaft.app.role.repository.UserRoleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** シフト予算の閾値警告の宛先を権限所有側で解決する。 */
@Service
@NamedInterface("shift-budget-threshold")
@RequiredArgsConstructor
public class ShiftBudgetThresholdRecipientsApi {
    private final UserRoleRepository roles;

    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public List<Long> findRecipientUserIds(long organizationId) {
        Set<Long> recipients = new TreeSet<>(roles.findAdminUserIdsByOrganizationId(organizationId));
        recipients.addAll(roles.findUserIdsByOrganizationIdAndPermissionName(organizationId, "BUDGET_ADMIN"));
        return List.copyOf(recipients);
    }
}
