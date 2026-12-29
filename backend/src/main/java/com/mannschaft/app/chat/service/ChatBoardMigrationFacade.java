package com.mannschaft.app.chat.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.service.BulletinThreadService;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 移行元の存在秘匿と移行先の作成認可を、書き込みトランザクションの外で行う。 */
@Service
@RequiredArgsConstructor
public class ChatBoardMigrationFacade {

    private final ChatMessageRepository messageRepository;
    private final ChatChannelAccessGuard channelAccessGuard;
    private final ChatChannelLifecycleAccess channelLifecycleAccess;
    private final BulletinThreadService bulletinThreadService;
    private final ChatChannelWriteTransaction channelWriteTransaction;
    private final ChatBoardMigrationService migrationService;

    public Long migrateToBoard(Long rootMessageId, Long targetBoardId, ScopeType scopeType, Long categoryId,
            String title, boolean copyHistory, Long requesterId) {
        ChatMessageEntity root = messageRepository.findById(rootMessageId)
                .orElseThrow(() -> new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND));
        ChatChannelEntity channel = channelAccessGuard.channelOfMessage(root);
        ChatChannelMutationScope.Snapshot source = channelLifecycleAccess.capture(channel);
        channelAccessGuard.requireMembershipRowOrConceal(channel, requesterId, ChatErrorCode.MESSAGE_NOT_FOUND);
        channelLifecycleAccess.requireParentPresent(source, ChatErrorCode.MESSAGE_NOT_FOUND);
        List<ExpectedGeneration> target = authorizeTarget(scopeType, targetBoardId, categoryId, requesterId);

        return channelWriteTransaction.executeWithAdditionalParents(source, ChatErrorCode.MESSAGE_NOT_FOUND, target,
                () -> {
                    messageRepository.findById(rootMessageId)
                            .filter(current -> source.channelId().equals(current.getChannelId()))
                            .orElseThrow(() -> new BusinessException(ChatErrorCode.MESSAGE_NOT_FOUND));
                    return migrationService.migrateToBoard(rootMessageId, targetBoardId, scopeType, categoryId,
                            title, copyHistory, requesterId);
                });
    }

    private List<ExpectedGeneration> authorizeTarget(ScopeType scopeType, Long scopeId, Long categoryId,
            Long requesterId) {
        ScopeLifecycleKind targetKind = switch (scopeType) {
            case TEAM -> ScopeLifecycleKind.TEAM;
            case ORGANIZATION -> ScopeLifecycleKind.ORGANIZATION;
            default -> null;
        };
        if (targetKind == null) {
            // 大会・村等の既存の認可は、共通ロックの対象外。
            return List.of();
        }
        if (scopeId == null) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        long generation = channelLifecycleAccess.captureGeneration(targetKind, scopeId);
        bulletinThreadService.requireStandardThreadCreationAccess(scopeType, scopeId, requesterId, categoryId);
        channelLifecycleAccess.requireParentPresent(targetKind, scopeId, CommonErrorCode.COMMON_002);
        return List.of(new ExpectedGeneration(targetKind, scopeId, generation, CommonErrorCode.COMMON_002));
    }
}
