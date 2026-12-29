package com.mannschaft.app.actionmemo.dto;

import com.mannschaft.app.todo.service.TodoMutationScope;

/** 行動メモの保存前に確認した関連 TODO の識別子と親の状態。 */
public record ActionMemoTodoWriteScope(Long todoId, TodoMutationScope scope, boolean live) {
}
