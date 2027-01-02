package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.dto.ReplyResponse;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
class BulletinReplyWriteTransaction {

    private final ScopeLifecycleLockService locks;

    @Transactional
    ReplyResponse execute(ExpectedGeneration expected, Supplier<ReplyResponse> save) {
        lock(expected);
        return save.get();
    }

    @Transactional
    void executeDeletion(ExpectedGeneration expected, Runnable delete) {
        lock(expected);
        delete.run();
    }

    private void lock(ExpectedGeneration expected) {
        locks.lockAndCheckGeneration(expected.kind(), expected.id(), expected.generation(), expected.rejectionCode());
    }
}
