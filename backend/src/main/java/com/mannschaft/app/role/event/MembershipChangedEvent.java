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
 * @param appliedInIssuingTransaction 同期で行う後始末を発行元のトランザクションで済ませた再発行か（CMP-261124-0159）。
 *                   一括退出（{@code MembershipsBulkEndedEvent}）をコミット後に 1 件ずつ再発行するときだけ true。発行元が
 *                   認可キャッシュ世代（1 回）・チーム系チャンネルの参加行・{@code teams.member_count} を集合演算で確定済みなので、
 *                   {@code RolePermissionCacheMembershipListener}・{@code ChatMembershipRevokeListener}・{@code TeamMemberCountListener}
 *                   は重ねて処理しない（遅れて届いても、退出後の再加入・再招待で付いた参加行や人数を取り違えない）
 * @param organizationAdminRevoked 同じ変更で組織の ADMIN 資格を失ったか（CHANGED の場合のみ）
 */
public record MembershipChangedEvent(
        Long userId,
        String scopeType,
        Long scopeId,
        ChangeType changeType,
        boolean appliedInIssuingTransaction,
        boolean organizationAdminRevoked
) {

    /** 通常の所属変更（認可キャッシュ世代は購読側が同じトランザクションで進める）。 */
    public MembershipChangedEvent(Long userId, String scopeType, Long scopeId, ChangeType changeType) {
        this(userId, scopeType, scopeId, changeType, false, false);
    }

    /** 一括退出からの再発行では ADMIN 降格の情報は持たない。 */
    public MembershipChangedEvent(Long userId, String scopeType, Long scopeId, ChangeType changeType,
                                  boolean appliedInIssuingTransaction) {
        this(userId, scopeType, scopeId, changeType, appliedInIssuingTransaction, false);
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
