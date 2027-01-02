package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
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
        if (scope.lifecycleKind() != null) {
            requireChannel(snapshot, notFound);
        }
        return write.get();
    }

    /** 未読writerだけ、ロック待ち前の親確認snapshotをロック後へ持ち越さない。 */
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    <T> T executeUnread(ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound, Supplier<T> write) {
        // 両入口とも同じTXで実行する。隔離レベルを変えるための自己呼出しではない。
        return execute(snapshot, notFound, write);
    }

    /** チャットと他の親を同時に更新する場合も、共通の順序でまとめて取得する。 */
    @Transactional
    <T> T executeWithAdditionalParents(ChatChannelMutationScope.Snapshot source, ErrorCode sourceNotFound,
            List<ExpectedGeneration> additionalParents, Supplier<T> write) {
        ChatChannelMutationScope scope = source.scope();
        if (!scope.hasValidParent()) {
            throw new BusinessException(sourceNotFound);
        }
        List<ExpectedGeneration> expected = new ArrayList<>(additionalParents.size() + 1);
        if (scope.lifecycleKind() != null) {
            expected.add(new ExpectedGeneration(scope.lifecycleKind(), scope.lifecycleId(),
                    source.generation(), sourceNotFound));
        }
        expected.addAll(additionalParents);
        if (!expected.isEmpty()) {
            lifecycleLockService.lockAndCheckGenerations(expected);
        }
        requireChannel(source, sourceNotFound);
        return write.get();
    }

    private void requireChannel(ChatChannelMutationScope.Snapshot snapshot, ErrorCode notFound) {
        if (channelRepository.findById(snapshot.channelId()).filter(snapshot.scope()::matches).isEmpty()) {
            throw new BusinessException(notFound);
        }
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
