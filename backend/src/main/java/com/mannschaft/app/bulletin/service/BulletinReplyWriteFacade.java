package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.ReplyResponse;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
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

/** 返信の作成・編集における親スコープの世代確認。既存の認可と作者確認は各 HTTP 入口が行う。 */
@Service
@RequiredArgsConstructor
public class BulletinReplyWriteFacade {

    private final BulletinReplyRepository replies;
    private final BulletinThreadRepository threads;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final BulletinReplyService replyService;
    private final BulletinReplyWritePrecheck precheck;
    private final BulletinReplyWriteTransaction transaction;

    public Optional<Target> captureScoped(ScopeType type, Long scopeId, Long threadId) {
        return capture(type, scopeId, threadId, CommonErrorCode.COMMON_002);
    }

    public Optional<Target> captureThread(Long threadId) {
        var thread = findThread(threadId, BulletinErrorCode.THREAD_NOT_FOUND);
        return capture(thread.getScopeType(), thread.getScopeId(), threadId, BulletinErrorCode.THREAD_NOT_FOUND);
    }

    public Optional<Target> captureReply(Long replyId) {
        var reply = replies.findById(replyId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.REPLY_NOT_FOUND));
        var thread = findThread(reply.getThreadId(), BulletinErrorCode.REPLY_NOT_FOUND);
        return capture(thread.getScopeType(), thread.getScopeId(), thread.getId(), BulletinErrorCode.REPLY_NOT_FOUND);
    }

    public ReplyResponse create(Target target, Long parentId, Long userId, String body) {
        return write(target, () -> replyService.createWithScopeLock(
                target.type(), target.scope().id(), target.threadId(), parentId, userId, body));
    }

    public ReplyResponse update(Target target, Long replyId, Long userId, String body) {
        return write(target, () -> replyService.updateWithScopeLock(
                target.type(), target.scope().id(), target.threadId(), replyId, userId, body));
    }

    public void delete(Target target, Long replyId, Long userId) {
        ExpectedGeneration expected = target.scope();
        boolean authorizedAsOwner = precheck.precheckDelete(
                target.type(), expected.id(), target.threadId(), replyId, userId);
        requireLiveScope(expected);
        transaction.executeDeletion(expected, () -> replyService.deleteWithScopeLock(
                target.type(), expected.id(), target.threadId(), replyId, userId, authorizedAsOwner));
    }

    private BulletinThreadEntity findThread(Long threadId, ErrorCode notFound) {
        return threads.findById(threadId).orElseThrow(() -> new BusinessException(notFound));
    }

    private Optional<Target> capture(ScopeType type, Long scopeId, Long threadId, ErrorCode rejectionCode) {
        if (type != ScopeType.TEAM && type != ScopeType.ORGANIZATION) {
            return Optional.empty();
        }
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(type.name());
        var scope = new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), rejectionCode);
        return Optional.of(new Target(type, threadId, scope));
    }

    private ReplyResponse write(Target target, Supplier<ReplyResponse> save) {
        ExpectedGeneration expected = target.scope();
        requireLiveScope(expected);
        return transaction.execute(expected, save);
    }

    private void requireLiveScope(ExpectedGeneration expected) {
        var parent = switch (expected.kind()) {
            case TEAM -> teams.readCommittedState(expected.id());
            case ORGANIZATION -> organizations.readCommittedState(expected.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(expected.rejectionCode());
        }
    }

    public record Target(ScopeType type, Long threadId, ExpectedGeneration scope) {
    }
}
