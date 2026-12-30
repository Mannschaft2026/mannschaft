package com.mannschaft.app.todo.policy;

import com.mannschaft.app.todo.TodoScopeType;

/**
 * 可否の判定に使う TODO の属性（他ドメインへ Entity を渡さないための値）。
 *
 * @param todoId    TODO ID
 * @param scopeType TODO の実際のスコープ種別
 * @param scopeId   TODO の実際のスコープ ID（PERSONAL は持ち主の利用者 ID）
 * @param createdBy 作成者
 */
public record TodoTarget(Long todoId, TodoScopeType scopeType, Long scopeId, Long createdBy) {
}
