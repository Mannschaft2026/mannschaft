package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.ProjectStatus;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.util.List;

/** 通常のスコープ閲覧権限で見える生存プロジェクトの候補だけを公開する。 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetOptionProjectReadService {

    private final ProjectRepository projectRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    public ProjectOptions projects(Long userId, TodoScopeType scopeType, Long scopeId,
                                   ProjectStatus status, int page, int size) {
        if (!scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType.name())) {
            return new ProjectOptions(List.of(), 0);
        }
        PageRequest pageable = PageRequest.of(page, size, Sort.by("dueDate").ascending().and(Sort.by("id")));
        Page<ProjectEntity> projects = projectRepository.findByScopeTypeAndScopeIdAndStatusAndDeletedAtIsNull(
                scopeType, scopeId, status, pageable);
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
