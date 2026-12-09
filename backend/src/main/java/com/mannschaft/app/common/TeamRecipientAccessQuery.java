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
     * {@link #findActiveExplicitAdmins} に、ACTIVE・非削除の SYSTEM_ADMIN（単体の {@code isSystemAdmin} と同じ条件）を
     * 加えたユーザー（CMP-261124-0159 PR-SA。門の単体判定は在籍確認を通過した SYSTEM_ADMIN に親チーム上限を課さないため、
     * 一括判定でも同じ条件で通す。F00 §20.2 規則 6）。照会は 1 本。
     */
    Set<Long> findActiveExplicitAdminsOrSystemAdmins(Long teamId, Collection<Long> userIds);
}
