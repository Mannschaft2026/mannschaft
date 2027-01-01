package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class SurveyBulletinThreadWriteTransaction {

    private final ScopeLifecycleLockService locks;

    @Transactional
    <T> T write(ExpectedGeneration scope, Supplier<T> operation) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        return operation.get();
    }
}
