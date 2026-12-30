package com.mannschaft.app.todo.security;

import com.mannschaft.app.todo.TodoScopeType;

/**
 * 認可を通った TODO。スコープは<b>その TODO の実際のもの</b>で、入口のパスから渡された値ではない
 * （個人の入口はチーム・組織の TODO にも届くため、以後の処理はこの値を使う）。
 */
public record AuthorizedTodo(Long todoId, TodoScopeType scopeType, Long scopeId) {
}
