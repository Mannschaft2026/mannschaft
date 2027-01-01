package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.todo.TodoScopeType;

/** 認可時に固定したTODOのスコープと論理削除世代。PERSONALは世代0。 */
public record TodoMutationScope(TodoScopeType scopeType, Long scopeId, long generation, ErrorCode rejectionCode) {
    /** scope級の通常書込は既存の403へ畳む。 */
    public TodoMutationScope(TodoScopeType scopeType, Long scopeId, long generation) {
        this(scopeType, scopeId, generation, CommonErrorCode.COMMON_002);
    }
}
