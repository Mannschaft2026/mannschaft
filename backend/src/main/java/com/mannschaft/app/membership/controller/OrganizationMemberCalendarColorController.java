package com.mannschaft.app.membership.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.membership.dto.MemberCalendarColorResponse;
import com.mannschaft.app.membership.dto.UpdateMemberCalendarColorRequest;
import com.mannschaft.app.membership.service.ScopeMemberCalendarSettingService;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN/DEPUTYの既存認可で組織メンバー色を管理する。 */
@RestController
@RequestMapping("/api/v1/organizations/{orgPublicId}/members/{memberUserId}/calendar-color")
@RequiredArgsConstructor
public class OrganizationMemberCalendarColorController {
    private final OrganizationService organizationService;
    private final AccessControlService accessControlService;
    private final ScopeMemberCalendarSettingService settingService;
    private final ScopeLifecycleLockService lifecycleLockService;
    private final OrganizationWaiverScopeLifecycleQuery lifecycleQuery;

    @PatchMapping
    public ResponseEntity<ApiResponse<MemberCalendarColorResponse>> override(
            @PathVariable String orgPublicId, @PathVariable Long memberUserId,
            @Valid @RequestBody UpdateMemberCalendarColorRequest request) {
        ExpectedGeneration scope = scopeForWrite(orgPublicId);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), scope.id(), scope.kind().name());
        return ResponseEntity.ok(ApiResponse.of(settingService.override(
                scope, memberUserId, request.calendarColor())));
    }

    @DeleteMapping
    public ResponseEntity<ApiResponse<MemberCalendarColorResponse>> reset(
            @PathVariable String orgPublicId, @PathVariable Long memberUserId) {
        ExpectedGeneration scope = scopeForWrite(orgPublicId);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), scope.id(), scope.kind().name());
        return ResponseEntity.ok(ApiResponse.of(settingService.reset(scope, memberUserId)));
    }

    private ExpectedGeneration scopeForWrite(String orgPublicId) {
        Long id = organizationService.resolveOrgId(orgPublicId);
        long generation = lifecycleLockService.readGeneration(ScopeLifecycleKind.ORGANIZATION, id);
        if (lifecycleQuery.readCommittedState(id).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(OrgErrorCode.ORG_001);
        }
        return new ExpectedGeneration(ScopeLifecycleKind.ORGANIZATION, id, generation, OrgErrorCode.ORG_001);
    }
}
