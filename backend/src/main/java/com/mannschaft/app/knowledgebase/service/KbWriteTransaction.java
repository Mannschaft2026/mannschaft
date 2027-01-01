package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

/** 既存のKB書き込み取引に共通行のロックを持たせる。作成時はこの後にslug専用のロックが続く。 */
@Component
@RequiredArgsConstructor
class KbWriteTransaction {

    private final ScopeLifecycleLockService lifecycleLockService;

    @Transactional
    <T> T execute(ExpectedGeneration scope, Supplier<T> write) {
        lifecycleLockService.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        return write.get();
    }
}
