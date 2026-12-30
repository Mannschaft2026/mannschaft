package com.mannschaft.app.common;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * メンバーシップ・ロール・権限を確認する認可の共通契約。
 * 呼び出し側へ業務実装やトランザクション管理の型を公開しない。
 */
public interface AccessControlService {

    /** 運営スコープの値。スコープ種別の列挙値へ変換せず認可入口で扱う。 */
    String PLATFORM_SCOPE_TYPE = "PLATFORM";

    /** TEAM所属の集合照会キー。 */
    record TeamUserKey(Long teamId, Long userId) { }

    /** SYSTEM_ADMINの全体昇格を使わない在籍資格。 */
    record TeamMembershipState(boolean active, boolean regularMemberOrAbove) { }

    /** 候補のTEAM在籍資格を2照会で返す。本人の公開状態は呼び出し側で確認する。 */
    Map<TeamUserKey, TeamMembershipState> getTeamMembershipStates(java.util.Collection<TeamUserKey> keys);

    /** 非メンバーを403で拒否する。 */
    void checkMembership(Long userId, Long scopeId, String scopeType);

    /** スコープに在籍するメンバーか判定する。 */
    boolean isMember(Long userId, Long scopeId, String scopeType);

    /** スコープに在籍中のメンバーIDを一括取得する。 */
    List<Long> listActiveMemberIds(Long scopeId, String scopeType);

    /** 在籍中の正式メンバーまたはスコープ管理者か判定する。 */
    boolean isRegularMemberOrAbove(Long userId, Long scopeId, String scopeType);

    /** 正式メンバー以上でなければ403で拒否する。 */
    void checkRegularMemberOrAbove(Long userId, Long scopeId, String scopeType);

    /** スコープに正式メンバーとして在籍中のIDを一括取得する。 */
    List<Long> listActiveRegularMemberIds(Long scopeId, String scopeType);

    /** 直接所属または組織配下の応答母集団への所属を判定する。 */
    boolean isMemberOrDescendant(Long userId, Long scopeId, String scopeType);

    /** SUPPORTERを含める設定に従って応答母集団への所属を判定する。 */
    boolean isMemberOrDescendant(Long userId, Long scopeId, String scopeType, boolean includeSupporters);

    /** 直接所属または組織配下の応答母集団への所属を要求する。 */
    void checkMembershipOrDescendant(Long userId, Long scopeId, String scopeType);

    /** SUPPORTERを含める設定に従って応答母集団への所属を要求する。 */
    void checkMembershipOrDescendant(Long userId, Long scopeId, String scopeType,
            boolean includeSupporters);

    /** スコープの有効ロール名を返す。該当しなければnull。 */
    String getRoleName(Long userId, Long scopeId, String scopeType);

    /** 権限ロールと所属ロールから最強の有効ロール名を返す。 */
    String resolveEffectiveRoleName(Long userId, Long scopeId, String scopeType);

    /** 候補者の有効ロール名を2照会で一括解決する。 */
    Map<Long, String> resolveEffectiveRoleNames(
            java.util.Collection<Long> userIds, Long scopeId, String scopeType);

    /** 組織への直接所属と配下チームの所属を合成してロール名を一括解決する。 */
    Map<Long, String> resolveEffectiveRoleNamesIncludingOrgDescendants(
            java.util.Collection<Long> userIds, Long organizationId);

    /** スコープのSUPPORTERか判定する。 */
    boolean isSupporter(Long userId, Long scopeId, String scopeType);

    /** 当該スコープのADMINまたはDEPUTY_ADMINか判定する。 */
    boolean isAdminOrAbove(Long userId, Long scopeId, String scopeType);

    /** 当該スコープのADMINか判定する。 */
    boolean isAdmin(Long userId, Long scopeId, String scopeType);

    /** 指定ロール以上の有効ロールを持つか判定する。 */
    boolean hasRoleOrAbove(Long userId, Long scopeId, String scopeType, String requiredRoleName);

    /** ADMINまたはDEPUTY_ADMINでなければ403で拒否する。 */
    void checkAdminOrAbove(Long userId, Long scopeId, String scopeType);

    /** スコープADMIN本人のみ許可し、SYSTEM_ADMINは拒否する。 */
    void checkScopeAdminOnly(Long userId, Long scopeId, String scopeType);

    /** スコープADMIN本人で、SYSTEM_ADMINではないか判定する。 */
    boolean canActAsScopeAdminOnly(Long userId, Long scopeId, String scopeType);

    /** 組織ADMIN、または指定権限を持つDEPUTY_ADMINであることを要求する。 */
    void checkAdminOrHasPermission(Long userId, Long scopeId, String scopeType, String permissionName);

    /** TEAMまたはORGANIZATIONのADMIN、あるいは指定権限を持つDEPUTY_ADMINか判定する。 */
    boolean hasAdminOrPermissionInScope(
            Long userId, Long scopeId, String scopeType, String permissionName);

    /**
     * 当該スコープに、指定ユーザー以外のADMIN、または指定権限を持つDEPUTY_ADMINが1人以上いるか判定する。
     * 数えるのはそのスコープ自身のロール・権限グループのみ（SYSTEM_ADMIN・他スコープ・親子スコープは数えない）。
     */
    boolean hasOtherAdminOrPermissionHolderInScope(
            Long excludedUserId, Long scopeId, String scopeType, String permissionName);

    /** 当該スコープのADMIN、または指定権限を持つDEPUTY_ADMINであることを要求する。 */
    void checkAdminOrHasPermissionInScope(
            Long userId, Long scopeId, String scopeType, String permissionName);

    /**
     * {@link #resolveScopeManagerRole} の結果。{@link #hasAdminOrPermissionInScope} と {@link #isAdminOrAbove} の
     * 2 つの判定を 1 回で返す形（CMP-261224-1608）。
     *
     * <ul>
     *   <li>{@link #ADMIN}・{@link #PERMITTED_DEPUTY}: {@link #hasAdminOrPermissionInScope} が真</li>
     *   <li>{@link #UNPERMITTED_DEPUTY}: {@link #isAdminOrAbove} は真だが {@link #hasAdminOrPermissionInScope} は偽
     *       （指定権限の無い DEPUTY_ADMIN、または DEPUTY_ADMIN の在籍が無い人）</li>
     *   <li>{@link #NONE}: {@link #isAdminOrAbove} が偽（MEMBER・SUPPORTER・ロール無し・SYSTEM_ADMIN だけ・退会済み・非 ACTIVE）</li>
     * </ul>
     */
    enum ScopeManagerRole {
        ADMIN, PERMITTED_DEPUTY, UNPERMITTED_DEPUTY, NONE;

        /** {@link #hasAdminOrPermissionInScope} が真か。 */
        public boolean permitted() {
            return this == ADMIN || this == PERMITTED_DEPUTY;
        }
    }

    /**
     * 当該スコープでの管理系ロールの形を返す（CMP-261224-1608）。判定の意味論は {@link #hasAdminOrPermissionInScope}・
     * {@link #isAdminOrAbove} と同一で、照会は有効な利用者のスコープのロール 1 本（DEPUTY_ADMIN のときだけ権限の 1 本を足す）。
     * SYSTEM_ADMIN を特別扱いしない。
     *
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    ScopeManagerRole resolveScopeManagerRole(Long userId, Long scopeId, String scopeType, String permissionName);

    /**
     * 当該スコープの在籍中（{@code left_at IS NULL}）の所属ロール種別（{@code MEMBER} / {@code SUPPORTER}）を 1 本の照会で返す
     * （CMP-261224-1608）。在籍が無ければ空。{@link #isMember}・{@link #isSupporter} と同じ在籍の条件で、両者を同じ読み取りから
     * 判定するために使う（2 回に分けて読むと、その間の加入・付け替えで食い違う）。
     */
    Set<String> findActiveMembershipRoleKinds(Long userId, Long scopeId, String scopeType);

    /** SYSTEM_ADMINか判定する。 */
    boolean isSystemAdmin(Long userId);

    /** 未削除かつACTIVEの利用者か判定する。複数スコープの最新ロール解決で一度だけ使う。 */
    boolean isActiveUser(Long userId);

    /** SYSTEM_ADMINでなければ403で拒否する。 */
    void checkSystemAdmin(Long userId);

    /** PLATFORMはSYSTEM_ADMIN、他スコープはスコープ管理者であることを要求する。 */
    void checkAdminOrAboveIncludingPlatform(Long userId, Long scopeId, String scopeType);

    /** 対象者が唯一のSYSTEM_ADMINであれば既存の退会拒否エラーを投げる。 */
    void checkNotLastSystemAdmin(Long userId);

    /** 当該スコープの指定権限を要求する。 */
    void checkPermission(Long userId, Long scopeId, String scopeType, String permissionName);

    /** 当該スコープの指定権限を持つか判定する。 */
    boolean hasPermission(Long userId, Long scopeId, String scopeType, String permissionName);

    /** 本人または当該スコープのADMIN以上であることを要求する。 */
    void checkOwnerOrAdmin(Long currentUserId, Long resourceOwnerId,
            Long scopeId, String scopeType);

    /** 見守り者から対象者へのACTIVEなケアリンクを要求する。 */
    void checkCareLink(Long watcherUserId, Long careRecipientUserId);

    /** 見守り者から対象者へのACTIVEなケアリンクの有無を返す。nullのIDはfalse。 */
    boolean hasActiveCareLink(Long watcherUserId, Long careRecipientUserId);

    /** 現在のACTIVE所属のスコープIDと参加日時を返す。 */
    Map<Long, LocalDateTime> findActiveMembershipJoinedAtByScope(Long userId, String scopeType);

    /** 指定スコープのACTIVEなdistinctメンバー数を返す。 */
    int countActiveDistinctMembers(String scopeType, Long scopeId);

    /** 複数スコープのACTIVEなdistinctメンバー数を一括取得する。 */
    Map<Long, Integer> countActiveDistinctMembersByScopes(
            String scopeType, java.util.Collection<Long> scopeIds);

    /** 権限ロールと在籍情報の和集合から所属スコープIDを列挙する。 */
    Set<Long> findAffiliatedScopeIds(Long userId, String scopeType);

    /** ADMINまたはDEPUTY_ADMINとして管理するスコープIDを列挙する。 */
    Set<Long> findAdminOrAboveScopeIds(Long userId, String scopeType);

    /**
     * ADMIN、または指定 permission を<b>権限グループで委任された</b> DEPUTY_ADMIN か（CMP-261224-1218）。
     *
     * <p>{@link #hasAdminOrPermissionInScope} との違いは、DEPUTY_ADMIN の経路が {@code role_permissions} の既定付与を
     * 数えないことだけ（F01.2: 副管理者は委任された権限だけ）。MEMBER は権限グループがあっても通さない。
     * {@code MANAGE_CONTENT} の判定はこちらを使う。</p>
     *
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    boolean hasAdminOrDelegatedPermissionInScope(Long userId, Long scopeId, String scopeType, String permissionName);

    /** {@link #hasAdminOrDelegatedPermissionInScope} の例外版。違反時は 403（COMMON_002）。 */
    void checkAdminOrHasDelegatedPermissionInScope(Long userId, Long scopeId, String scopeType, String permissionName);

    /**
     * チームの在籍中の ADMIN と、指定した権限を持つ在籍中の DEPUTY_ADMIN のユーザー ID（通知の宛先の候補。CMP-261216-1048 PR-3）。
     * {@code RoleService#getAdminAndPermittedDeputyUserIdsByTeamId} と同じ定義。在籍のアーカイブ・SUPPORTER 行は見ないので、
     * 宛先には {@code ScopeContentAccessGate#listActiveTeamAdminRecipients} を使う。
     */
    List<Long> listTeamAdminAndPermittedDeputyIds(Long teamId, String permissionName);
}
