package com.mannschaft.app.membership.event;

import com.mannschaft.app.membership.domain.ScopeType;

/**
 * メンバーシップが終了したことを表すドメインイベント（F15.3）。
 *
 * <p>{@link com.mannschaft.app.membership.service.MembershipService#leave} で
 * memberships に left_at がセットされた直後に発火される。サポータ関係終了も含む。</p>
 *
 * <p>受信側の典型例:</p>
 * <ul>
 *   <li>{@code com.mannschaft.app.scopefolder.listener.MembershipEventListener} —
 *       マイスコープフォルダから該当アイテムを物理削除（dangling 防止 / 設計書 §9.6）</li>
 * </ul>
 *
 * <p>設計書: docs/features/F15.3_scope_folder_integration.md §6.5 / §13④</p>
 *
 * @param userId    対象ユーザーID（必須）
 * @param scopeType スコープ種別（TEAM / ORGANIZATION）
 * @param scopeId   スコープID（team_id または organization_id）
 */
// bulkReplay（CMP-261124-0159）: 一括退出（MembershipsBulkEndedEvent）を MembershipsBulkEndedEventAdapter が 1 件ずつ再発行したもの。
// 非同期（event-pool）の購読側は人数分のタスクを積まないよう、一括イベント側で 1 件として処理し、これは見送る。
// endedAt（CMP-261124-0159）: 加入期間を終えた瞬間（left_at と同じ時刻）。null 可。後始末が遅れて届いても
// 「終えた加入期間に由来するもの（この時刻以前に作られたもの）」だけを対象にするために使う（退出後の再加入を取り違えない）。
public record MembershipEndedEvent(
        Long userId,
        ScopeType scopeType,
        Long scopeId,
        java.time.Instant endedAt,
        boolean bulkReplay
) {

    /**
     * 終了時刻を載せない従来の形（購読側は終了時刻で絞らない）。
     */
    public MembershipEndedEvent(Long userId, ScopeType scopeType, Long scopeId) {
        this(userId, scopeType, scopeId, null, false);
    }

    /** 1 件ずつの退出（{@code MembershipService#leave}）が終了時刻つきで発行する形。 */
    public MembershipEndedEvent(Long userId, ScopeType scopeType, Long scopeId, java.time.Instant endedAt) {
        this(userId, scopeType, scopeId, endedAt, false);
    }

    public MembershipEndedEvent {
        if (userId == null) {
            throw new IllegalArgumentException("userId must not be null");
        }
        if (scopeType == null) {
            throw new IllegalArgumentException("scopeType must not be null");
        }
        if (scopeId == null) {
            throw new IllegalArgumentException("scopeId must not be null");
        }
    }
}
