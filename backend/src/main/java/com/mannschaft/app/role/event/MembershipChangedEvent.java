package com.mannschaft.app.role.event;

/**
 * F02.2.1: スコープに対するメンバーシップ（ロール割当）が変化したことを表すドメインイベント。
 *
 * <p>RoleService の {@code assignRole} / {@code changeRole} / {@code removeMember} /
 * {@code leaveScope} / {@code transferOwnership} で発火される。
 * 認可キャッシュ世代は同一トランザクションの commit 前に更新し、ダッシュボード機能は
 * {@code @TransactionalEventListener(AFTER_COMMIT)} で当該ユーザーの表示キャッシュを無効化する。</p>
 *
 * <p>本クラスは「定義のみ」で外部 API 互換性は持たない。アプリケーション内部のみで利用される。</p>
 *
 * <p>設計書: docs/features/F02.2.1_dashboard_widget_role_visibility.md §5（キャッシュ戦略）</p>
 *
 * @param userId     対象ユーザーID（必須）
 * @param scopeType  スコープ種別。{@code TEAM} または {@code ORGANIZATION}（必須）
 * @param scopeId    スコープID（必須）
 * @param changeType 変更種別（{@link ChangeType#ASSIGNED} / {@link ChangeType#CHANGED} /
 *                   {@link ChangeType#REMOVED}）
 * @param permissionCacheGenerationAdvanced 認可キャッシュ世代を発行元が既に進めて確定済みか（CMP-261124-0159）。
 *                   一括退出（{@code MembershipsBulkEndedEvent}）をコミット後に 1 件ずつ再発行するときだけ true にし、
 *                   {@code RolePermissionCacheMembershipListener} は世代を重ねて進めない（同じ世代行を人数分更新しない）
 */
public record MembershipChangedEvent(
        Long userId,
        String scopeType,
        Long scopeId,
        ChangeType changeType,
        boolean permissionCacheGenerationAdvanced
) {

    /** 通常の所属変更（認可キャッシュ世代は購読側が同じトランザクションで進める）。 */
    public MembershipChangedEvent(Long userId, String scopeType, Long scopeId, ChangeType changeType) {
        this(userId, scopeType, scopeId, changeType, false);
    }

    /**
     * メンバーシップ変更種別。
     */
    public enum ChangeType {
        /** 新規ロール割当（assignRole / transferOwnership で対象ユーザーが新規昇格） */
        ASSIGNED,
        /** 既存ロールの変更（changeRole / transferOwnership の現オーナーダウングレード） */
        CHANGED,
        /** ロール解除・除名・退会（removeMember / leaveScope） */
        REMOVED
    }

    public MembershipChangedEvent {
        if (userId == null) {
            throw new IllegalArgumentException("userId must not be null");
        }
        if (scopeType == null || scopeType.isBlank()) {
            throw new IllegalArgumentException("scopeType must not be blank");
        }
        if (scopeId == null) {
            throw new IllegalArgumentException("scopeId must not be null");
        }
        if (changeType == null) {
            throw new IllegalArgumentException("changeType must not be null");
        }
    }
}
