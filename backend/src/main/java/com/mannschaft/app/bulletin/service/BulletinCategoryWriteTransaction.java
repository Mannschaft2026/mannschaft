package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class BulletinCategoryWriteTransaction {

    private final ScopeLifecycleLockService locks;

    @Transactional
    <T> T execute(ExpectedGeneration scope, Supplier<T> save) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        return save.get();
    }
}
