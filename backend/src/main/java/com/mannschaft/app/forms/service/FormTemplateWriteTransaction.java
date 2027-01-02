package com.mannschaft.app.forms.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.forms.dto.FormTemplateResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class FormTemplateWriteTransaction {

    private final ScopeLifecycleLockService locks;

    @Transactional
    FormTemplateResponse write(ExpectedGeneration scope, Supplier<FormTemplateResponse> save) {
        lock(scope);
        return save.get();
    }

    /** 更新・公開の既存の分離レベルとテンプレート行の取得順を保つ。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    FormTemplateResponse writeReadCommitted(ExpectedGeneration scope, Supplier<FormTemplateResponse> save) {
        lock(scope);
        return save.get();
    }

    @Transactional
    void delete(ExpectedGeneration scope, Runnable save) {
        lock(scope);
        save.run();
    }

    private void lock(ExpectedGeneration scope) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
    }
}
