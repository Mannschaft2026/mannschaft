package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.*;
import com.mannschaft.app.bulletin.dto.ReplyResponse;
import com.mannschaft.app.bulletin.entity.*;
import com.mannschaft.app.bulletin.repository.*;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.service.TournamentContactAccessService;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.service.PostingIdentityService;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 返信書込前の認可と対象確認。作者照会は呼出元でこの処理の後に行う。 */
@Component
@RequiredArgsConstructor
public class BulletinReplyWritePrecheck {
    private static final int MAX_REPLY_DEPTH = 4;
    private final BulletinReplyRepository replyRepository;
    private final BulletinThreadRepository threadRepository;
    private final BulletinThreadService threadService;
    private final BulletinSurveyDraftGate surveyDraftGate;
    private final BulletinAccessGuard accessGuard;
    private final BulletinMapper bulletinMapper;
    private final PostingIdentityService postingIdentityService;
    private final VillageBulletinAccessService villageBulletinAccessService;
    private final TournamentContactAccessService tournamentContactAccessService;

    /** 応答の作者照会に先立ち、作成権限と対象を確認する。書込時にも同じ検証を行う。 */
    public ReplyResponse precheckCreate(ScopeType scope, Long scopeId, Long threadId, Long userId, Long parentId) {
        accessGuard.checkMembershipForWrite(userId, scope, scopeId);
        BulletinThreadEntity thread = threadService.findThreadOrThrow(scope, scopeId, threadId);
        validateCreateTarget(thread, parentId);
        return ReplyResponse.builder().authorId(userId).build();
    }

    public ReplyResponse precheckCreateGlobal(Long threadId, Long parentId, Long userId) {
        BulletinThreadEntity thread = findThreadByIdOrThrow(threadId);
        if (isTournamentScope(thread.getScopeType())) {
            tournamentContactAccessService.checkPost(toContactScope(thread.getScopeType()), thread.getScopeId(), userId);
        } else if (thread.getScopeType() == ScopeType.VILLAGE) {
            postingIdentityService.validatePostingIdentity(userId, thread.getScopeVillageId(), VillageSubjectType.USER, userId);
        } else {
            accessGuard.checkMembershipForWrite(userId, thread.getScopeType(), thread.getScopeId());
            threadService.findThreadOrThrow(thread.getScopeType(), thread.getScopeId(), threadId);
        }
        validateCreateTarget(thread, parentId);
        return ReplyResponse.builder().authorId(userId).build();
    }

    public ReplyResponse precheckNestedCreate(Long parentId, Long userId) {
        BulletinReplyEntity parent = findReplyByIdOrThrow(parentId);
        return precheckCreateGlobal(parent.getThreadId(), parentId, userId);
    }

    private void validateCreateTarget(BulletinThreadEntity thread, Long parentId) {
        if (!thread.isWritable()) {
            throw new BusinessException(thread.getIsLocked() ? BulletinErrorCode.THREAD_LOCKED : BulletinErrorCode.THREAD_ARCHIVED);
        }
        if (parentId != null) {
            BulletinReplyEntity parent = replyRepository.findByIdAndThreadId(parentId, thread.getId())
                    .orElseThrow(() -> new BusinessException(BulletinErrorCode.PARENT_REPLY_MISMATCH));
            if ((parent.getDepth() == null ? 0 : parent.getDepth()) + 1 > MAX_REPLY_DEPTH) {
                throw new BusinessException(BulletinErrorCode.REPLY_DEPTH_EXCEEDED);
            }
        }
    }

    public ReplyResponse precheckUpdate(ScopeType scope, Long scopeId, Long threadId, Long replyId, Long userId) {
        accessGuard.checkScopeContentAccess(userId, scope, scopeId);
        BulletinThreadEntity thread = threadService.findThreadOrThrow(scope, scopeId, threadId);
        BulletinReplyEntity reply = findReplyOrThrow(threadId, replyId);
        if (!java.util.Objects.equals(reply.getAuthorId(), userId) || reply.getAuthorId() == null) {
            throw new BusinessException(BulletinErrorCode.NOT_AUTHOR);
        }
        if (Boolean.TRUE.equals(thread.getIsLocked())) throw new BusinessException(BulletinErrorCode.THREAD_LOCKED);
        return bulletinMapper.toReplyResponse(reply);
    }

    public ReplyResponse precheckUpdateGlobal(Long replyId, Long userId) {
        BulletinReplyEntity reply = findReplyByIdOrThrow(replyId);
        BulletinThreadEntity thread = findThreadByIdOrThrow(reply.getThreadId());
        if (isTournamentScope(thread.getScopeType())) {
            boolean owner = reply.getAuthorId() != null && reply.getAuthorId().equals(userId);
            if (!owner || Boolean.TRUE.equals(thread.getIsLocked())) {
                tournamentContactAccessService.checkPost(toContactScope(thread.getScopeType()), thread.getScopeId(), userId);
            }
        } else if (thread.getScopeType() == ScopeType.VILLAGE) {
            if (reply.getAuthorId() == null || !reply.getAuthorId().equals(userId)) {
                throw new BusinessException(BulletinErrorCode.NOT_AUTHOR);
            }
            if (Boolean.TRUE.equals(thread.getIsLocked())) {
                villageBulletinAccessService.checkVillageBulletinModerator(thread.getScopeVillageId(), userId);
            }
        } else {
            return precheckUpdate(thread.getScopeType(), thread.getScopeId(), thread.getId(), replyId, userId);
        }
        return bulletinMapper.toReplyResponse(reply);
    }

    /** 所属と対象を確認し、本人以外には既存のコンテンツ管理権限を要求する。 */
    boolean precheckDelete(ScopeType scope, Long scopeId, Long threadId, Long replyId, Long userId) {
        accessGuard.checkMembershipForWrite(userId, scope, scopeId);
        threadService.findThreadOrThrow(scope, scopeId, threadId);
        BulletinReplyEntity reply = findReplyOrThrow(threadId, replyId);
        boolean isOwner = userId.equals(reply.getAuthorId());
        if (!isOwner) {
            accessGuard.requireManageContent(userId, scope, scopeId);
        }
        return isOwner;
    }

    private BulletinReplyEntity findReplyByIdOrThrow(Long id) {
        return replyRepository.findById(id).orElseThrow(() -> new BusinessException(BulletinErrorCode.REPLY_NOT_FOUND));
    }
    private BulletinReplyEntity findReplyOrThrow(Long threadId, Long id) {
        return replyRepository.findByIdAndThreadId(id, threadId).orElseThrow(() -> new BusinessException(BulletinErrorCode.REPLY_NOT_FOUND));
    }
    private BulletinThreadEntity findThreadByIdOrThrow(Long id) {
        BulletinThreadEntity thread = threadRepository.findById(id).orElseThrow(() -> new BusinessException(BulletinErrorCode.THREAD_NOT_FOUND));
        surveyDraftGate.requireVisible(thread, BulletinErrorCode.THREAD_NOT_FOUND);
        return thread;
    }
    private static boolean isTournamentScope(ScopeType scope) {
        return scope == ScopeType.TOURNAMENT || scope == ScopeType.TOURNAMENT_DIVISION;
    }
    private static ContactSpaceScopeType toContactScope(ScopeType scope) {
        return scope == ScopeType.TOURNAMENT ? ContactSpaceScopeType.TOURNAMENT : ContactSpaceScopeType.TOURNAMENT_DIVISION;
    }
}
