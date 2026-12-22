package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogReactionResponse;
import com.mannschaft.app.cms.repository.BlogPostReactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ブログ記事リアクション（みたよ！）サービス。記事への「みたよ！」の追加・削除を担当する。
 *
 * <p><b>取引の境界</b>: 追加・削除は、まず取引の外で {@link BlogPostIdReadGate#assertReadableById} を通し
 * （他ドメインの Service をそれぞれの取引で呼ぶ）、通ったあとに {@link BlogReactionWriter} の cms 内の取引で書き込む。
 * そのため本クラスはクラス単位の {@code @Transactional} を持たない（D-3T 番人、CLAUDE.md DB 設計の原則 #5）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogReactionService {

    private final BlogPostReactionRepository reactionRepository;
    private final BlogPostIdReadGate postIdReadGate;
    private final BlogReactionWriter reactionWriter;

    /**
     * 記事に「みたよ！」リアクションを追加する。
     *
     * <p>CMP-261125-2120: 記事を slug で引く詳細と同じ判定（スコープの門・記事の F00・titleHidden の有料ゲート）を
     * {@link BlogPostIdReadGate#assertReadableById} で先に適用し、読める記事にだけリアクションを許可する。
     * 読めない記事は不存在 ID と同一の {@link CmsErrorCode#POST_NOT_FOUND}（404 CMS_001）に畳む（存在オラクル対策）。</p>
     *
     * @param blogPostId 記事ID
     * @param userId     ユーザーID
     * @return レスポンスDTO（みたよ！状態・件数）
     */
    public BlogReactionResponse addReaction(Long blogPostId, Long userId) {
        postIdReadGate.assertReadableById(blogPostId, userId);
        long mitayoCount = reactionWriter.add(blogPostId, userId);
        log.info("ブログみたよ！追加: blogPostId={}, userId={}", blogPostId, userId);
        return new BlogReactionResponse(blogPostId, true, (int) mitayoCount);
    }

    /**
     * 記事の「みたよ！」リアクションを削除する。
     *
     * <p>CMP-261125-2120: {@link #addReaction} と同一の理由で {@link BlogPostIdReadGate#assertReadableById} を
     * 先に適用する。過去に付けた みたよ！ があっても、いま読めない記事なら不存在と同一の 404 CMS_001 を返し、行を消さない。</p>
     *
     * @param blogPostId 記事ID
     * @param userId     ユーザーID
     * @return レスポンスDTO（みたよ！状態・件数）
     */
    public BlogReactionResponse removeReaction(Long blogPostId, Long userId) {
        postIdReadGate.assertReadableById(blogPostId, userId);
        long mitayoCount = reactionWriter.remove(blogPostId, userId);
        log.info("ブログみたよ！削除: blogPostId={}, userId={}", blogPostId, userId);
        return new BlogReactionResponse(blogPostId, false, (int) mitayoCount);
    }

    /**
     * 記事のリアクション状態を取得する。
     *
     * @param blogPostId 記事ID
     * @param userId     ユーザーID（nullの場合はみたよ=false）
     * @return レスポンスDTO（みたよ！状態・件数）
     */
    @Transactional(readOnly = true)
    public BlogReactionResponse getReactionStatus(Long blogPostId, Long userId) {
        long mitayoCount = reactionRepository.countByBlogPostId(blogPostId);
        boolean mitayo = userId != null && reactionRepository.existsByBlogPostIdAndUserId(blogPostId, userId);
        return new BlogReactionResponse(blogPostId, mitayo, (int) mitayoCount);
    }
}
