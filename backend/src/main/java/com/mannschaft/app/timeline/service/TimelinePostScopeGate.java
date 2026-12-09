package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 投稿 ID で開く経路（詳細・返信一覧・更新・削除・リアクション・投票・ブックマーク等）が範囲外スコープ（村）の投稿に
 * 当たったとき、閉鎖中は 403 {@code FEATURE_GATE_001} にする、タイムライン側の独立した部品（陣 A3-5）。
 * 呼び出しは {@link TimelinePostScopeInterceptor}（{@code /api/v1/timeline/posts/**}・{@code bookmarks/**}）の 1 箇所。
 *
 * <h2>順序（範囲外 ID の実在を漏らさない）</h2>
 * <p>閉鎖の 403 は<b>本来その投稿が見える人にだけ</b>返す。{@link TimelinePostVisibilityAccessGuard#isVisible}
 * （既存の閲覧判定。村は村の所属者）が偽の人・不在 ID は何も投げず素通しし、従来の応答（404）に任せる。</p>
 *
 * <p>tx は持たない（閲覧判定は他ドメインの Repository へ届くため、Controller 層の Interceptor からだけ呼ぶ）。</p>
 */
@Component
@RequiredArgsConstructor
public class TimelinePostScopeGate {

    private final ExtendedScopeTypeGuard scopeTypeGuard;
    private final TimelinePostRepository postRepository;
    private final TimelinePostVisibilityAccessGuard postVisibilityGuard;

    /**
     * 閉鎖中に範囲外スコープの投稿が見える人なら 403 {@code FEATURE_GATE_001} を投げる。
     * 不在・範囲内の投稿・見えない人・開放中は何もしない。
     */
    public void requireOpenForViewer(Long postId, Long userId) {
        requireOpen(postId, userId, false);
    }

    /**
     * 書き込み経路版。見える人に加えて、<b>投稿の本人</b>（村を抜けて見えなくなった元の所属者を含む）にも 403
     * {@code FEATURE_GATE_001} を投げる。本人は見えなくても自分の投稿を書き換えられるため、閉鎖中に素通しにしない。
     * 本人以外で見えない人は従来の応答に任せる。
     */
    public void requireOpenForWriter(Long postId, Long userId) {
        requireOpen(postId, userId, true);
    }

    private void requireOpen(Long postId, Long userId, boolean write) {
        if (postId == null || userId == null || !scopeTypeGuard.shouldExcludeOutOfScope()) {
            return;
        }
        TimelinePostEntity post = postRepository.findById(postId).orElse(null);
        if (post == null || post.getScopeType() != PostScopeType.VILLAGE) {
            return;
        }
        boolean owner = write && userId.equals(post.getUserId());
        if (!owner && !postVisibilityGuard.isVisible(post, userId)) {
            return;
        }
        scopeTypeGuard.requireInScope(post.getScopeType());
    }
}
