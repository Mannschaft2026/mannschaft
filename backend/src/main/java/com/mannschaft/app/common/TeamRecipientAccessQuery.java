package com.mannschaft.app.common;

import java.util.Collection;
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

    /**
     * カルテの担当者になれる利用者（CMP-261206-1753・CMP-261207-0105）を一括で判定し、指定 ID のうち条件を満たす利用者 ID を返す。
     * native クエリ 1 本で、ユーザー数に比例しない。
     *
     * <p>条件（すべての AND）: そのチームに在籍中の行（{@code left_at}・{@code archived_at} が NULL）がある・
     * そのチームに在籍中（{@code left_at IS NULL}）の SUPPORTER 種別の行が無い・利用者が未削除かつ ACTIVE・
     * そのチームの {@code user_roles} が ADMIN / DEPUTY_ADMIN（permission は問わない。SYSTEM_ADMIN を特別扱いしない）。
     * 担当者の条件の定義はここ 1 か所に置き、単件の {@link ScopeContentAccessGate#isActiveTeamStaff} と候補一覧
     * {@link ScopeContentAccessGate#listActiveTeamStaffIds} の両方がこれを使う。</p>
     */
    Set<Long> findActiveTeamStaff(Long teamId, Collection<Long> userIds);
}
