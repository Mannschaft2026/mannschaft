package com.mannschaft.app.todo.dto;

import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;

/** 関連ドメインの状態変更に必要な、対象 TODO のスコープと現在状態。 */
public record TodoStatusTarget(TodoScopeType scopeType, Long scopeId, TodoStatus status) {
}
