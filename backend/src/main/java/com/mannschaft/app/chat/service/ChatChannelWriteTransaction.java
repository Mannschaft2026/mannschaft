package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

/** 認可済みの親スコープを、チャットの書き込みと同じトランザクションで保護する。 */
@Component
@RequiredArgsConstructor
class ChatChannelWriteTransaction {

    private final ScopeLifecycleLockService lifecycleLockService;
    private final ChatChannelRepository channelRepository;

    @Transactional
    <T> T execute(ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound, Supplier<T> write) {
        ChatChannelMutationScope scope = snapshot.scope();
        lockParent(scope, snapshot.generation(), notFound);
        if (scope.lifecycleKind() != null
                && channelRepository.findById(snapshot.channelId()).filter(scope::matches).isEmpty()) {
            throw new BusinessException(notFound);
        }
        return write.get();
    }

    /** 新規作成ではチャンネルIDが無いので、認可済みの親だけを先にロックする。 */
    @Transactional
    <T> T executeCreation(ChatChannelMutationScope scope, long generation, ErrorCode notFound, Supplier<T> write) {
        lockParent(scope, generation, notFound);
        return write.get();
    }

    private void lockParent(ChatChannelMutationScope scope, long generation, ErrorCode notFound) {
        if (!scope.hasValidParent()) {
            throw new BusinessException(notFound);
        }
        if (scope.lifecycleKind() != null) {
            lifecycleLockService.lockAndCheckGeneration(scope.lifecycleKind(), scope.lifecycleId(), generation, notFound);
        }
    }
}
