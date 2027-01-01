package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class BulletinThreadWriteTransaction {

    private final ScopeLifecycleLockService locks;

    @Transactional
    ThreadResponse execute(ExpectedGeneration scope, Supplier<ThreadResponse> save) {
        locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        return save.get();
    }
}
