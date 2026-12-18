package com.mannschaft.app.cms.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.BlogPostResponse.BlogPostScopeDto;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ブログ記事応答のスコープから退会者のユーザー ID（{@code userId}・{@code authorId}）を外す（CMP-261218-1621）。
 *
 * <p>退会者 = users 行が無い（パージ済み）／論理削除済み（退会受付中）／ID 0。凍結など未退会のユーザーは対象外。
 * DB の作者列は孤児 ID のまま残し（V104.001・F19.1 §11.1）、API の応答だけを null にする。</p>
 *
 * <p>照会は {@link UserStatusLookupService#filterExisting} で、返却ページの {@code userId} と {@code authorId} の集合を
 * 統合して1回だけ行う。対象が全 null・0 なら照会しない。照会の例外は握りつぶさず伝播する（旧 ID を素通しした応答を
 * 返さない）。呼び出し元は取引を持たない Controller 層の部品・非取引の読取に限る（D-3T: cms の取引の中から auth を呼ばない）。</p>
 */
final class BlogPostWithdrawnUserIds {

    private BlogPostWithdrawnUserIds() {
    }

    /**
     * 退会者の {@code scope.userId}・{@code scope.authorId} を null にした応答の一覧を返す（順序は入力と同じ）。
     *
     * @param userStatusLookupService auth の照会窓口
     * @param posts                   記事応答の一覧（null 要素・スコープ欠落を含んでよい）
     * @return 退会者の ID を null にした一覧
     */
    static List<BlogPostResponse> hide(UserStatusLookupService userStatusLookupService, List<BlogPostResponse> posts) {
        Set<Long> candidates = new HashSet<>();
        for (BlogPostResponse post : posts) {
            BlogPostScopeDto scope = post == null ? null : post.getScope();
            if (scope == null) {
                continue;
            }
            addIfPositive(candidates, scope.userId());
            addIfPositive(candidates, scope.authorId());
        }
        Set<Long> existing = candidates.isEmpty() ? Set.of() : userStatusLookupService.filterExisting(candidates);
        return posts.stream()
                .map(post -> {
                    BlogPostScopeDto scope = post == null ? null : post.getScope();
                    if (scope == null || (scope.userId() == null && scope.authorId() == null)) {
                        return post;
                    }
                    Long userId = keepIfExisting(existing, scope.userId());
                    Long authorId = keepIfExisting(existing, scope.authorId());
                    if (java.util.Objects.equals(userId, scope.userId())
                            && java.util.Objects.equals(authorId, scope.authorId())) {
                        return post;
                    }
                    return post.withScope(scope.withUserIds(userId, authorId));
                })
                .toList();
    }

    /** 実在（未退会）なら ID を、退会者・null なら null を返す（Set.of() は contains(null) で NPE のため null を先に弾く）。 */
    private static Long keepIfExisting(Set<Long> existing, Long id) {
        return id != null && existing.contains(id) ? id : null;
    }

    private static void addIfPositive(Set<Long> ids, Long id) {
        if (id != null && id > 0) {
            ids.add(id);
        }
    }
}
