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
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN/DEPUTYの既存認可でチームメンバー色を管理する。 */
@RestController
@RequestMapping("/api/v1/teams/{teamPublicId}/members/{memberUserId}/calendar-color")
@RequiredArgsConstructor
public class TeamMemberCalendarColorController {
    private final TeamService teamService;
    private final AccessControlService accessControlService;
    private final ScopeMemberCalendarSettingService settingService;
    private final ScopeLifecycleLockService lifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery lifecycleQuery;

    @PatchMapping
    public ResponseEntity<ApiResponse<MemberCalendarColorResponse>> override(
            @PathVariable String teamPublicId, @PathVariable Long memberUserId,
            @Valid @RequestBody UpdateMemberCalendarColorRequest request) {
        ExpectedGeneration scope = scopeForWrite(teamPublicId);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), scope.id(), scope.kind().name());
        return ResponseEntity.ok(ApiResponse.of(settingService.override(
                scope, memberUserId, request.calendarColor())));
    }

    @DeleteMapping
    public ResponseEntity<ApiResponse<MemberCalendarColorResponse>> reset(
            @PathVariable String teamPublicId, @PathVariable Long memberUserId) {
        ExpectedGeneration scope = scopeForWrite(teamPublicId);
        accessControlService.checkAdminOrAbove(SecurityUtils.getCurrentUserId(), scope.id(), scope.kind().name());
        return ResponseEntity.ok(ApiResponse.of(settingService.reset(scope, memberUserId)));
    }

    private ExpectedGeneration scopeForWrite(String teamPublicId) {
        Long id = teamService.resolveTeamId(teamPublicId);
        long generation = lifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, id);
        if (lifecycleQuery.readCommittedState(id).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(TeamErrorCode.TEAM_001);
        }
        return new ExpectedGeneration(ScopeLifecycleKind.TEAM, id, generation, TeamErrorCode.TEAM_001);
    }
}
