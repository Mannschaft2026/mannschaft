package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.CreateThreadRequest;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.bulletin.dto.UpdateThreadRequest;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.function.Supplier;

/** 通常のスレッド作成・編集を認可し、親スコープの削除と直列化する。 */
@Service
@RequiredArgsConstructor
public class BulletinThreadWriteFacade {

    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final BulletinThreadRepository threads;
    private final BulletinThreadWritePrecheck precheck;
    private final BulletinThreadWriteAuthor authors;
    private final BulletinThreadWriteTransaction transaction;
    private final BulletinThreadService threadService;

    public ThreadResponse createThread(ScopeType type, Long scopeId, Long userId, CreateThreadRequest request) {
        var scope = capture(type, scopeId, CommonErrorCode.COMMON_002);
        if (scope.isPresent()) {
            precheck.requireCreate(type, scopeId, userId, request.getCategoryId());
        }
        return write(scope, () -> threadService.createThread(type, scopeId, userId, request));
    }

    public ThreadResponse updateThread(ScopeType type, Long scopeId, Long threadId, Long userId,
            UpdateThreadRequest request) {
        var scope = capture(type, scopeId, BulletinErrorCode.THREAD_NOT_FOUND);
        Long author = precheck.scoped(type, scopeId, threadId, userId,
                BulletinThreadWritePrecheck.Operation.EDIT, false, null);
        return update(scope, author, () -> threadService.updateThread(type, scopeId, threadId, userId, request));
    }

    public ThreadResponse updateThreadGlobal(Long threadId, Long userId, UpdateThreadRequest request) {
        // 帰属は入力でなく保存済みのスレッドから取る。認可・下書きの秘匿判定は既存の全体用チェックに委譲する。
        var thread = threads.findById(threadId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.THREAD_NOT_FOUND));
        var scope = capture(thread.getScopeType(), thread.getScopeId(), BulletinErrorCode.THREAD_NOT_FOUND);
        Long author = precheck.global(threadId, userId, true);
        return update(scope, author, () -> threadService.updateThreadGlobal(threadId, userId, request));
    }

    private ThreadResponse update(Optional<ExpectedGeneration> scope, Long author, Supplier<ThreadResponse> save) {
        var withdrawn = authors.prepare(() -> author);
        return authors.mask(write(scope, save), withdrawn);
    }

    private ThreadResponse write(Optional<ExpectedGeneration> scope, Supplier<ThreadResponse> save) {
        if (scope.isEmpty()) {
            return save.get();
        }
        ExpectedGeneration expected = scope.get();
        var parent = switch (expected.kind()) {
            case TEAM -> teams.readCommittedState(expected.id());
            case ORGANIZATION -> organizations.readCommittedState(expected.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(expected.rejectionCode());
        }
        return transaction.execute(expected, save);
    }

    private Optional<ExpectedGeneration> capture(ScopeType type, Long scopeId, ErrorCode rejectionCode) {
        if (type != ScopeType.TEAM && type != ScopeType.ORGANIZATION) {
            return Optional.empty();
        }
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(type.name());
        return Optional.of(new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), rejectionCode));
    }
}
