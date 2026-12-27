package com.mannschaft.app.common;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 1 チームの複数ユーザーについて、門の単体判定（{@link ScopeContentAccessGate#canAccessScopeContent}）と同じ条件を
 * 一括で組み立てるための読み取り契約（CMP-261124-0159 PR-D3。TODO 引き継ぎの宛先検証用）。
 *
 * <p>実装は {@link com.mannschaft.app.common.visibility.MembersOnlyTeamQueryService} と同じく共通基盤に置き、
 * 他ドメインの Repository を使わない（native クエリ）。{@code @Transactional} 入口からの越境到達を作らない。</p>
 */
public interface TeamRecipientAccessQuery {

    /**
     * 離脱していない（{@code left_at IS NULL}。アーカイブ済みを含む。単体の {@code isMember} と同じ条件）在籍を持つユーザーを
     * キーに、正規メンバー行（{@code role_kind = MEMBER}）を持つか否かを返す。在籍の無いユーザーはキーに含まれない。
     */
    Map<Long, Boolean> findCurrentMembers(Long teamId, Collection<Long> userIds);

    /**
     * 利用者が ACTIVE・非削除で、当該チームの ADMIN / DEPUTY_ADMIN ロールを持つユーザー（単体の
     * {@code isAdminOrAbove} と同じ条件）。
     */
    Set<Long> findActiveExplicitAdmins(Long teamId, Collection<Long> userIds);

    /** {@link #findActiveExplicitAdmins} の組織版（当該組織の ADMIN / DEPUTY_ADMIN ロールを持つ ACTIVE・非削除の利用者）。 */
    Set<Long> findActiveExplicitOrganizationAdmins(Long organizationId, Collection<Long> userIds);

    /** 実在し、未削除かつ ACTIVE な利用者。 */
    Set<Long> findActiveUsers(Collection<Long> userIds);

    /** 担当スタッフになれる権限の名前（V308 でカタログへ登録。チームの MEMBER 向け権限グループ経由で MEMBER に付与する）。 */
    String SERVE_AS_STAFF_PERMISSION = "SERVE_AS_STAFF";

    /**
     * カルテ・施術記録の担当者になれる利用者（CMP-261206-1753・CMP-261207-0105・CMP-261216-1048）を一括で判定し、
     * 指定 ID のうち条件を満たす利用者 ID を返す。native クエリ 1 本で、ユーザー数に比例しない。
     *
     * <p>条件: {@link #findActiveMemberKindMembers} の在籍条件（そのチームに在籍中の行（{@code left_at}・{@code archived_at} が
     * NULL）がある・在籍中の SUPPORTER 種別の行が無い・利用者が未削除かつ ACTIVE）を満たし、かつ次のどちらか。</p>
     * <ul>
     *   <li>そのチームの {@code user_roles} が ADMIN / DEPUTY_ADMIN（permission は問わない。SYSTEM_ADMIN を特別扱いしない）。</li>
     *   <li>削除されていないそのチームの MEMBER 向け（{@code target_role='MEMBER'}）権限グループで
     *       {@link #SERVE_AS_STAFF_PERMISSION} を持つ（組織の権限グループ・DEPUTY_ADMIN 向けグループは数えない）。</li>
     * </ul>
     *
     * <p>{@code hasPermission(SERVE_AS_STAFF)} とは同じではない（権限なしの DEPUTY_ADMIN は担当者になれる・在籍と SUPPORTER の
     * 条件が加わる・組織のグループは数えない）。実効ロールが ADMIN / DEPUTY_ADMIN の人は既に前者の腕で真なので、後者の腕は
     * 実効ロールが MEMBER の人にだけ意味を持つ（MEMBER 向けグループの権限が実効権限に入るのと同じ範囲）。
     * 担当者の条件の定義はここ 1 か所に置き、単件の {@link ScopeContentAccessGate#isActiveTeamStaff}・候補一覧
     * {@link ScopeContentAccessGate#listActiveTeamStaffIds}・一括の {@link ScopeContentAccessGate#filterActiveTeamStaff} がこれを使う。</p>
     */
    Set<Long> findActiveTeamStaff(Long teamId, Collection<Long> userIds);

    /**
     * チームに MEMBER 種別で在籍する有効な利用者（CMP-261216-1048。通知の宛先の在籍確認用）を一括で判定する。
     * native クエリ 1 本で、ユーザー数に比例しない。
     *
     * <p>条件は {@link #findActiveTeamStaff} から「ロール・権限の腕」を除いたもの（在籍中の行（{@code left_at}・
     * {@code archived_at} が NULL）が 1 つ以上・在籍中の SUPPORTER 種別の行が無い・利用者が未削除かつ ACTIVE）。
     * 両者の在籍条件は同じ文面で、{@code TeamRecipientAccessQueryMembershipParityIT} が同じ状態表で固定する。</p>
     */
    Set<Long> findActiveMemberKindMembers(Long teamId, Collection<Long> userIds);

    /**
     * {@link #findActiveMemberKindMembers} の組織版（CMP-261217-1436。募集管理の門の在籍確認をチームと同じ基準に揃える）。
     * 在籍条件は同じ定数（在籍中かつアーカイブされていない行が 1 つ以上・在籍中の SUPPORTER 種別の行が無い・利用者が未削除かつ
     * ACTIVE）で、スコープだけ ORGANIZATION にしたもの。native クエリ 1 本で、ユーザー数に比例しない。
     */
    Set<Long> findActiveMemberKindOrganizationMembers(Long organizationId, Collection<Long> userIds);

    /**
     * スコープ（TEAM / ORGANIZATION）の<b>有効な正式メンバー</b>の利用者 ID を昇順で返す（CMP-261225-2346。インシデントの
     * 担当者の検証と候補一覧が共有する）。native クエリ 1 本。
     *
     * <p>条件: 在籍中（{@code left_at IS NULL}。{@link ScopeContentAccessGate#canAccessScopeContentWithoutExemption} と同じく
     * アーカイブ済みの在籍も含む）の MEMBER 種別の行があり、在籍中の SUPPORTER 種別の行が無く、利用者が未削除かつ ACTIVE。
     * MEMBER 種別の在籍は親チーム上限の内側なので、結果は必ず同メソッドも通る。SYSTEM_ADMIN を特別扱いしない。</p>
     *
     * @param userId この利用者だけを判定する（null なら全員）
     */
    List<Long> findActiveRegularMemberIds(String scopeType, Long scopeId, Long userId);

    /**
     * {@link #findActiveMemberKindMembers} の向きを変えたもの: 1 人の利用者について、指定チーム群のうち MEMBER 種別で在籍する
     * チームを一括で判定する（CMP-261225-0240。業務アラートの予約の件数の対象を予約管理の門と同じ在籍条件で絞る）。
     * native クエリ 1 本で、チーム数に比例しない。在籍条件は {@link #findActiveMemberKindMembers} と同じ定数で組む。
     */
    Set<Long> findActiveMemberKindTeams(Long userId, Collection<Long> teamIds);
}
