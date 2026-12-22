package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.entity.BlogPostReactionEntity;
import com.mannschaft.app.cms.repository.BlogPostReactionRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * みたよ！の書込（cms ドメイン内の取引だけで完結させる部分）。
 *
 * <p>{@link BlogReactionService} が取引の外で {@link BlogPostIdReadGate} を通したあとに呼ぶ。
 * 取引の中で他ドメインへ届かないよう、ここでは cms の Repository だけを使う（D-3T 番人、CLAUDE.md DB 設計の原則 #5）。</p>
 */
@Component
@RequiredArgsConstructor
class BlogReactionWriter {

    private final BlogPostReactionRepository reactionRepository;

    /**
     * みたよ！を追加し、追加後の件数を返す。
     *
     * @throws BusinessException 既に追加済み（{@link CmsErrorCode#REACTION_ALREADY_EXISTS}）
     */
    @Transactional
    public long add(Long blogPostId, Long userId) {
        if (reactionRepository.existsByBlogPostIdAndUserId(blogPostId, userId)) {
            throw new BusinessException(CmsErrorCode.REACTION_ALREADY_EXISTS);
        }
        reactionRepository.save(BlogPostReactionEntity.builder()
                .blogPostId(blogPostId)
                .userId(userId)
                .build());
        return reactionRepository.countByBlogPostId(blogPostId);
    }

    /**
     * みたよ！を削除し、削除後の件数を返す。
     *
     * @throws BusinessException 未追加（{@link CmsErrorCode#REACTION_NOT_FOUND}）
     */
    @Transactional
    public long remove(Long blogPostId, Long userId) {
        if (!reactionRepository.existsByBlogPostIdAndUserId(blogPostId, userId)) {
            throw new BusinessException(CmsErrorCode.REACTION_NOT_FOUND);
        }
        reactionRepository.deleteByBlogPostIdAndUserId(blogPostId, userId);
        return reactionRepository.countByBlogPostId(blogPostId);
    }
}
