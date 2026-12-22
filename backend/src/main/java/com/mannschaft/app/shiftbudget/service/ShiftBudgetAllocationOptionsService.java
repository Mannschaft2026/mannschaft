package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.service.ShiftBudgetOptionBudgetReadService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.organization.service.ShiftBudgetOptionOrganizationReadService;
import com.mannschaft.app.shiftbudget.dto.ShiftBudgetAllocationOptionItem;
import com.mannschaft.app.shiftbudget.dto.ShiftBudgetAllocationOptionsResponse;
import com.mannschaft.app.todo.ProjectStatus;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.service.ShiftBudgetOptionProjectReadService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** 作成権限を判定し、各所有ドメインの候補を束ねる。トランザクションは開かない。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetAllocationOptionsService {

    private final ShiftBudgetAllocationService allocationService;
    private final ShiftBudgetOptionBudgetReadService budgetReadService;
    private final ShiftBudgetOptionOrganizationReadService organizationReadService;
    private final ShiftBudgetOptionProjectReadService projectReadService;

    public ShiftBudgetAllocationOptionsResponse options(Long organizationId, String kind, Long fiscalYearId,
                                                        String projectScope, Long teamId, ProjectStatus status,
                                                        int page, int size) {
        allocationService.requireAllocationCreationAccess(organizationId);
        organizationReadService.requireActiveOrganization(organizationId);
        return switch (kind) {
            case "fiscalYears" -> fiscalYears(organizationId);
            case "categories" -> categories(organizationId, fiscalYearId);
            case "teams" -> teams(organizationId);
            case "projects" -> projects(organizationId, projectScope, teamId, status, page, size);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
    }

    private ShiftBudgetAllocationOptionsResponse fiscalYears(Long organizationId) {
        List<ShiftBudgetAllocationOptionItem> items = budgetReadService.fiscalYears(organizationId).stream()
                .map(year -> new ShiftBudgetAllocationOptionItem(year.id(), year.name(), year.startDate(),
                        year.endDate(), year.status(), null, null))
                .toList();
        return new ShiftBudgetAllocationOptionsResponse(items, items.size());
    }

    private ShiftBudgetAllocationOptionsResponse categories(Long organizationId, Long fiscalYearId) {
        List<ShiftBudgetAllocationOptionItem> items = budgetReadService.categories(organizationId, fiscalYearId).stream()
                .map(category -> new ShiftBudgetAllocationOptionItem(category.id(), category.name(), null,
                        null, null, category.parentId(), category.categoryType()))
                .toList();
        return new ShiftBudgetAllocationOptionsResponse(items, items.size());
    }

    private ShiftBudgetAllocationOptionsResponse teams(Long organizationId) {
        List<ShiftBudgetAllocationOptionItem> items = organizationReadService.teams(organizationId).stream()
                .map(team -> new ShiftBudgetAllocationOptionItem(team.id(), team.name(), null, null, null, null, null))
                .toList();
        return new ShiftBudgetAllocationOptionsResponse(items, items.size());
    }

    private ShiftBudgetAllocationOptionsResponse projects(Long organizationId, String projectScope, Long teamId,
                                                         ProjectStatus status, int page, int size) {
        String scope = projectScope == null ? "organization" : projectScope;
        TodoScopeType scopeType;
        Long scopeId;
        if ("organization".equals(scope)) {
            scopeType = TodoScopeType.ORGANIZATION;
            scopeId = organizationId;
        } else if ("team".equals(scope) && teamId != null) {
            scopeType = TodoScopeType.TEAM;
            scopeId = teamId;
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (scopeType == TodoScopeType.TEAM
                && !organizationReadService.isActiveTeamInOrganization(organizationId, teamId)) {
            return new ShiftBudgetAllocationOptionsResponse(List.of(), 0);
        }
        ShiftBudgetOptionProjectReadService.ProjectOptions projects = projectReadService.projects(
                SecurityUtils.getCurrentUserId(), scopeType, scopeId,
                status == null ? ProjectStatus.ACTIVE : status, page, size);
        List<ShiftBudgetAllocationOptionItem> items = projects.items().stream()
                .map(project -> new ShiftBudgetAllocationOptionItem(project.id(), project.name(), null,
                        null, project.status(), null, null))
                .toList();
        return new ShiftBudgetAllocationOptionsResponse(items, projects.total());
    }
}
