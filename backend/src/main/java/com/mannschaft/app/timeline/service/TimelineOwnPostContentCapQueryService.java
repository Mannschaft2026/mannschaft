package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 個人ダッシュボードの「自分の投稿」から、閲覧できなくなったチームの投稿を除く照会（CMP-261124-0159・AC-0159-23）。
 *
 * <p>自分の投稿は投稿者 ID だけで取得するため、非公開チーム（{@code MEMBERS_AND_ABOVE}）から外された利用者や、
 * 在籍していても正式メンバー以上でない利用者に、そのチームへの過去の投稿が出てしまう。本照会は、自分の投稿が属する
 * チーム ID を投影で 1 回だけ引き、共通の門 {@link ScopeContentAccessGate#findTeamIdsBeyondContentCapWithoutExemption}（SYSTEM_ADMIN の免除なしの区分 (b)）で一括判定する。
 * 除くチームがあるときは、表示件数の制限を掛ける前にそれらを除いた条件で取得する（除外分で表示枠を欠けさせない）。
 * 問い合わせはチーム数・件数に比例しない。公開側のチーム・TEAM 以外のスコープの投稿は除かない。</p>
 *
 * <p>トランザクションを持たない（読み取りのみ）。</p>
 */
@Service
@RequiredArgsConstructor
public class TimelineOwnPostContentCapQueryService {

    private final TimelinePostRepository timelinePostRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 自分の投稿の表示用の要約のキー（Entity をドメイン外へ出さない。D-1 の API 境界）。 */
    public static final String KEY_ID = "id";
    /** 本文。 */
    public static final String KEY_CONTENT = "content";
    /** 投稿日時（従来の自分の投稿の応答と同じ値）。 */
    public static final String KEY_CREATED_AT = "created_at";
    /** リアクション数。 */
    public static final String KEY_REACTION_COUNT = "reaction_count";
    /** 返信数。 */
    public static final String KEY_REPLY_COUNT = "reply_count";

    /**
     * 閲覧者自身の最新投稿（公開済み・返信以外）を新しい順に最大 {@code limit} 件返す。閲覧できなくなったチーム
     * （親チーム上限を越えるチーム）への投稿は件数の制限より前に除く（除外分で表示枠を欠けさせない）。
     *
     * <p>問い合わせは「投稿が属するチーム ID の投影 1 本」＋「門の一括判定（非公開チームがあるときだけ在籍資格の一括取得）」
     * ＋「投稿の取得 1 本」で、チーム数・件数に比例しない。除くチームが無ければ従来と同じ取得を使う。</p>
     *
     * @param userId 閲覧者（投稿者）
     * @param limit  最大件数
     * @return 自分の投稿の要約（新しい順。キーは {@link #KEY_ID} ほか）
     */
    public List<Map<String, Object>> findOwnRecentPostsWithinTeamContentCap(Long userId, int limit) {
        if (userId == null || limit <= 0) {
            return List.of();
        }
        List<Long> teamIds = timelinePostRepository.findDistinctOwnPostScopeIds(userId, PostScopeType.TEAM);
        Set<Long> beyond = teamIds.isEmpty()
                ? Set.of()
                // 投稿者であることは現在の在籍を保証しないため、SYSTEM_ADMIN の上限免除をしない区分 (b)
                // （CMP-261124-0159 PR-SA・F00 §20.2 規則 6。TODO の担当行と同じ扱い）
                : scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId, teamIds);
        List<TimelinePostEntity> posts = beyond.isEmpty()
                ? timelinePostRepository.findByUserIdOrderByCreatedAtDesc(userId, PageRequests.of(0, limit))
                : timelinePostRepository.findOwnPostsExcludingScopeIds(
                        userId, PostScopeType.TEAM, beyond, PageRequests.of(0, limit));
        return posts.stream().map(TimelineOwnPostContentCapQueryService::toSummary).toList();
    }

    private static Map<String, Object> toSummary(TimelinePostEntity post) {
        Map<String, Object> summary = new HashMap<>();
        summary.put(KEY_ID, post.getId());
        summary.put(KEY_CONTENT, post.getContent());
        summary.put(KEY_CREATED_AT, post.getCreatedAt());
        summary.put(KEY_REACTION_COUNT, post.getReactionCount());
        summary.put(KEY_REPLY_COUNT, post.getReplyCount());
        return summary;
    }
}
