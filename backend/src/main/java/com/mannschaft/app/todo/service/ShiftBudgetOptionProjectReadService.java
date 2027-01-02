package com.mannschaft.app.todo.service;

import com.mannschaft.app.todo.ProjectStatus;
import com.mannschaft.app.todo.ProjectVisibility;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.security.ProjectAccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/** 利用者が「見る」をできる生存プロジェクトの候補だけを公開する（可否は {@link ProjectAccessGuard}）。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetOptionProjectReadService {

    private final ProjectRepository projectRepository;
    private final ProjectAccessGuard projectAccessGuard;

    public ProjectOptions projects(Long userId, TodoScopeType scopeType, Long scopeId,
                                   ProjectStatus status, int page, int size) {
        Set<ProjectVisibility> visibilities = projectAccessGuard.findViewableVisibilities(scopeType, scopeId, userId);
        if (visibilities.isEmpty()) {
            return new ProjectOptions(List.of(), 0);
        }
        PageRequest pageable = PageRequest.of(page, size, Sort.by("dueDate").ascending().and(Sort.by("id")));
        Page<ProjectEntity> projects = projectRepository
                .findByScopeTypeAndScopeIdAndStatusAndVisibilityInAndDeletedAtIsNull(
                        scopeType, scopeId, status, visibilities, pageable);
        List<ProjectOption> items = projects.getContent().stream()
                .map(project -> new ProjectOption(project.getId(), project.getTitle(), project.getStatus().name()))
                .toList();
        return new ProjectOptions(items, projects.getTotalElements());
    }

    public record ProjectOption(Long id, String name, String status) {
    }

    public record ProjectOptions(List<ProjectOption> items, long total) {
    }
}
