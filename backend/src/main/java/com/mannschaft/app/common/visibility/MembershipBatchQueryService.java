package com.mannschaft.app.common.visibility;

import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.repository.MembershipScopeRoleProjection;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleProjection;
import com.mannschaft.app.role.repository.UserRoleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * F00 共通可視性基盤のメンバーシップバッチ照会サービス。
 *
 * <p>1 リクエスト内で複数の {@code ContentVisibilityResolver} が共有する
 * {@link UserScopeRoleSnapshot} を、最小限の SQL 回数（最大 7 SQL）で構築する。
 * 設計書 {@code docs/features/F00_content_visibility_resolver.md} §10.2 / §11.6 / §15 D-14。</p>
 *
 * <p>設計書 D-14 の通り、{@code AccessControlService}（既存 12 メソッド）には手を入れず、
 * 本クラスをバルク判定専用 API として共通基盤側に新設している。</p>
 *
 * <p>SQL 数の上限（{@code orgWideScopes} 非空の最悪ケース）:</p>
 * <ol>
 *   <li>SystemAdmin 判定 1 回（{@code existsSystemAdminByUserId}）</li>
 *   <li>direct メンバーシップ（user_roles 権限ロール）1 回（{@code findByUserIdAndScopes}）</li>
 *   <li>direct ＋ 親 ORG で見つかった role_id → role_name の解決 1 回
 *       （{@code RoleRepository.findAllById}、空集合なら省略）。
 *       CMP-017b で親 ORG 側のロール名も必要になったが、direct と同じ IN 句へ合流させたため
 *       roles マスタ照会は snapshot あたり 1 回のまま（SQL 本数は増えていない）。</li>
 *   <li>{@code TEAM} → 親 ORG 解決 1 回（{@code TeamOrgMembershipRepository}）</li>
 *   <li>memberships の role_kind（MEMBER / SUPPORTER）を「direct スコープ ＋ 親 ORG」
 *       まとめて 1 回（{@code findActiveRoleKindsByUserAndScopes}、F00.5 §8.3）。
 *       direct / org で個別に引かず 1 バッチに統合している（SQL 数回帰の防止）。</li>
 *   <li>親 ORG の user_roles 権限ロール所属 1 回（{@code findByUserIdAndOrganizationIdIn}）</li>
 *   <li>非アクティブ親 ORG 抽出 1 回（{@code OrganizationRepository.findInactiveIdsByIdIn}、§11.6）</li>
 *   <li>direct に閲覧者のロールが MEMBER 未満の TEAM があるときのみ、非公開チームの ID 1 回（{@code MembersOnlyTeamQuery}、
 *       CMP-261124-0159・F00 §20.2）。閲覧者が MEMBER 以上のチームは上限が発動し得ないため問い合わせに載せない（§20.7）。
 *       未ログインでも撃つ（非公開チームの PUBLIC コンテンツも隠すため）。SystemAdmin では撃たない。</li>
 * </ol>
 *
 * <p>SystemAdmin 判定が hit した場合は早期 return で後続 SQL を一切発行しない。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MembershipBatchQueryService {

    /**
     * フェーズ M2: 下向き再帰（{@code ORGANIZATION_AND_DESCENDANTS}）展開の最大深さ。
     * サイクル防止上限。M1 の
     * {@code OrganizationMembershipService.MAX_ORG_DESCENDANT_DEPTH}（= 32）と一致させ、
     * 配信 universe と可視性の評価範囲を揃える。
     */
    static final int ORG_DESCENDANT_MAX_DEPTH = 32;

    private final UserRoleRepository userRoleRepository;
    private final RoleRepository roleRepository;
    private final ScopeAncestorResolver scopeAncestorResolver;
    private final OrganizationRepository organizationRepository;
    private final MembershipRepository membershipRepository;

    /**
     * CMP-261124-0159: 判定対象の所属チームのうち非公開チームの ID を引く（F00 §20.2 規則 5）。
     * TEAM スコープを含む判定でだけ 1 本撃つ（SystemAdmin・TEAM を含まない判定では撃たない）。
     */
    private final com.mannschaft.app.common.MembersOnlyTeamQuery membersOnlyTeamQuery;

    /**
     * ユーザー × 複数スコープのメンバーシップ・ロール情報を最小 SQL で取得する。
     *
     * <p>呼び出しパターン:</p>
     * <ul>
     *   <li>{@code userId == null}（匿名）→ {@link UserScopeRoleSnapshot#empty()} を返す（SQL 0 回）</li>
     *   <li>SystemAdmin → {@link UserScopeRoleSnapshot#systemAdmin()} を返す（SQL 1 回）</li>
     *   <li>それ以外 → directScopes / orgWideScopes に応じた SQL を発行</li>
     * </ul>
     *
     * @param userId         判定対象ユーザー（{@code null} 可: 匿名）
     * @param directScopes   直接所属判定の対象（MEMBERS_ONLY/SUPPORTERS_AND_ABOVE/ADMINS_ONLY 用）
     * @param orgWideScopes  ORGANIZATION_WIDE 判定の対象スコープ集合
     * @return 不変的に扱える {@link UserScopeRoleSnapshot}
     */
    public UserScopeRoleSnapshot snapshotForUser(
            Long userId,
            Set<ScopeKey> directScopes,
            Set<ScopeKey> orgWideScopes) {
        return snapshotForUser(userId, directScopes, orgWideScopes, Set.of());
    }

    /**
     * フェーズ M2: {@code descendantScopes}（{@code ORGANIZATION_AND_DESCENDANTS} 用の
     * 下向き再帰判定対象 ORG スコープ集合）を加えた拡張版。
     *
     * <p>{@code descendantScopes} が空のとき（＝従来の 3 引数版・新段を使わない Resolver）は
     * 下向き再帰 SQL を一切発行せず、生成される snapshot も従来 5 引数版と完全に同一であるため、
     * 既存挙動・SQL 数番人予算（最大 7）に影響しない。</p>
     *
     * <p>{@code descendantScopes} が非空のときのみ、{@code rootOrgIds} を集約して
     * {@link UserRoleRepository#findOrgRootsWhereUserIsDescendantMember} を
     * <b>1 バルク SQL</b> だけ追加発行する（{@code ORGANIZATION_WIDE} とは独立に集計し、
     * 新段 row が無ければ SQL 0）。非アクティブ判定（§11.6 鏡像）のため、対象 ORG を
     * {@code parentOrgs} へ {@code (ORGANIZATION, orgId) -> orgId} として合流させ、
     * {@code suspendedOrgIds} の抽出対象に含める。</p>
     *
     * @param userId          判定対象ユーザー（{@code null} 可: 匿名）
     * @param directScopes    直接所属判定の対象
     * @param orgWideScopes   {@code ORGANIZATION_WIDE}（上向き 1 段）判定の対象
     * @param descendantScopes {@code ORGANIZATION_AND_DESCENDANTS}（下向き再帰）判定の対象 ORG スコープ
     * @return 不変的に扱える {@link UserScopeRoleSnapshot}
     */
    public UserScopeRoleSnapshot snapshotForUser(
            Long userId,
            Set<ScopeKey> directScopes,
            Set<ScopeKey> orgWideScopes,
            Set<ScopeKey> descendantScopes) {
        if (userId == null) {
            // §20.2 規則 8: 未ログインでも非公開チームの中身（自身は PUBLIC でも）を隠すため、非公開チームの集合だけは引く。
            return UserScopeRoleSnapshot.empty().withMembersOnlyTeamIds(fetchMembersOnlyTeamIds(directScopes));
        }

        // SQL 1: SystemAdmin 判定（既存メソッド戻り値は long、>0 で SystemAdmin）
        boolean sysAdmin = userRoleRepository.existsSystemAdminByUserId(userId) > 0;
        if (sysAdmin) {
            return UserScopeRoleSnapshot.forSystemAdmin();
        }

        Set<ScopeKey> safeDirect = directScopes != null ? directScopes : Set.of();
        Set<ScopeKey> safeOrgWide = orgWideScopes != null ? orgWideScopes : Set.of();
        Set<ScopeKey> safeDescendant = descendantScopes != null ? descendantScopes : Set.of();

        // SQL 2: direct メンバーシップの user_roles 権限ロール行を取得（role_name 解決は後段でまとめる）
        List<UserRoleProjection> directRoles = fetchDirectRoles(userId, safeDirect);

        // SQL 3 (orgWideScopes が非空のみ): TEAM → 親 ORG 解決
        Map<ScopeKey, Set<Long>> parentOrgs = safeOrgWide.isEmpty()
                ? new HashMap<>()
                : new HashMap<>(scopeAncestorResolver.resolveParentOrgIds(safeOrgWide));

        // 新段（ORGANIZATION_AND_DESCENDANTS）の根 ORG 集合。ORGANIZATION スコープのみ対象。
        Set<Long> descendantRootOrgIds = collectDescendantRootOrgIds(safeDescendant);
        // §11.6 鏡像: 新段の根 ORG 自身の非アクティブ判定のため parentOrgs に自身を合流させる
        //（ORG スコープは parentOrg=自身。ScopeAncestorResolver と同じ規約）。
        for (Long rootOrgId : descendantRootOrgIds) {
            parentOrgs.putIfAbsent(new ScopeKey("ORGANIZATION", rootOrgId), Set.of(rootOrgId));
        }

        // SQL 4 (direct or 親 ORG が非空のみ): memberships の role_kind（MEMBER / SUPPORTER）を
        //        「direct スコープ ＋ 親 ORG」まとめて 1 バッチで取得する（F00.5 SQL 回帰根治）。
        //        direct 解決と org 解決で個別に membership を引くと snapshot あたり 2 SQL になり
        //        結合テストの SQL 数番人が回帰検知するため、ここで 1 SQL に統合し結果を使い回す。
        // 複数の親組織（F01.2.1 §9.2 #3）: 全親組織の和集合を 1 つの IN 句に載せる（SQL 本数は増えない）
        Set<Long> parentOrgIds = flattenOrgIds(parentOrgs);
        List<MembershipScopeRoleProjection> membershipRoleKinds =
                fetchMembershipRoleKinds(userId, safeDirect, parentOrgIds);

        // SQL 5 (parentOrgs が非空のみ): 親 ORG の user_roles 権限ロール所属行を取得。
        List<UserRoleProjection> orgRoles = fetchParentOrgRoles(userId, parentOrgIds);

        // SQL 6: role_id → role_name の解決。direct と親 ORG の role_id を 1 つの IN 句に集約し、
        //        roles マスタへの照会を snapshot あたり 1 回だけに保つ（CMP-017b で親 ORG 側の
        //        ロール名が必要になったが、ここで合流させたため SQL 本数は増えていない）。
        Map<Long, String> roleIdToName = resolveRoleNames(collectRoleIds(directRoles, orgRoles));

        // direct スコープの roleByScope を構築（user_roles 由来）
        Map<ScopeKey, String> roleByScope = buildDirectRoleByScope(directRoles, roleIdToName);

        // CMP-261124-0159 PR-SA: user_roles の権限ロールはあるが在籍（memberships）が無い TEAM（在籍を失ってロールだけ
        // 残った元管理者）。非公開チームでは上限の内側に数えない（門の isRegularMemberOrAbove と同じ規則）。追加の照会なし。
        Set<Long> roleOnlyTeamIds = collectRoleOnlyTeamIds(safeDirect, roleByScope, membershipRoleKinds);

        // direct スコープに該当する MEMBER / SUPPORTER のみを roleByScope へマージする。
        // （親 ORG 専属の所属は roleByScope を汚さず orgMemberOf 側に振り分ける）
        applyDirectMembershipRoleKinds(safeDirect, membershipRoleKinds, roleByScope);

        // 親 ORG の所属集合（真偽）と、CMP-017b で追加した親 ORG のロール名マップ。
        // どちらも SQL 4 / SQL 5 で取得済みの結果から組み立てるため追加クエリは無い。
        Set<ScopeKey> orgMemberOf = resolveOrgMembership(
                parentOrgIds, orgRoles, membershipRoleKinds);
        Map<ScopeKey, String> orgRoleByScope = resolveOrgRoleNames(
                parentOrgIds, orgRoles, roleIdToName, membershipRoleKinds);

        // SQL 7 (parentOrgs が非空のみ): 非アクティブ親 ORG / 当該 ORG 抽出 §11.6（新段の根も含む）
        Set<Long> suspendedOrgIds = resolveInactiveParentOrgs(parentOrgs);

        // SQL 8 (descendantScopes が非空のみ): 下向き再帰メンバーシップを 1 バルク SQL で解決。
        //        ORGANIZATION_WIDE とは独立に発行し、新段 row が無ければ SQL 0。
        //        CMP-017b: 同じ 1 クエリの結果から「所属集合」と「配下所属のロール名」を
        //        双方を組み立てる（SQL 本数は従来と同一）。
        List<UserRoleRepository.DescendantMembershipRoleProjection> descendantRows =
                fetchDescendantMembershipRoles(userId, descendantRootOrgIds);
        Set<Long> descendantMemberOfOrgIds = resolveDescendantMembership(descendantRows);
        Map<Long, String> descendantRoleByOrgId = resolveDescendantRoleNames(descendantRows);

        // SQL 9 (direct に TEAM があるときのみ): 非公開チームの ID（CMP-261124-0159・F00 §20.2 規則 5）。
        //        teams の主キー IN の 1 本。コンテンツ件数・チーム数に比例しない。リクエストをまたぐキャッシュは持たない。
        //        閲覧者がそのチームで既に MEMBER 以上なら上限は発動し得ない（isBeyondMembersOnlyTeamCap が常に偽）ため
        //        問い合わせに載せない。direct の TEAM すべてで MEMBER 以上なら 1 本も撃たない（在籍メンバーの閲覧で本数不変）。
        Set<Long> membersOnlyTeamIds = fetchMembersOnlyTeamIds(
                excludeTeamsWithMemberOrAbove(safeDirect, roleByScope, roleOnlyTeamIds));

        return new UserScopeRoleSnapshot(
                false, roleByScope, parentOrgs, orgMemberOf, suspendedOrgIds,
                descendantMemberOfOrgIds, orgRoleByScope, descendantRoleByOrgId, membersOnlyTeamIds, roleOnlyTeamIds);
    }

    /**
     * direct の TEAM のうち、{@code user_roles} の ADMIN / DEPUTY_ADMIN（{@code roleByScope} に入った user_roles 由来の行）は
     * あるが、在籍（{@code memberships} の離脱していない行）が無いチームの ID を返す（CMP-261124-0159 PR-SA）。
     *
     * <p>{@link #applyDirectMembershipRoleKinds} で在籍ロールをマージする<b>前</b>の {@code roleByScope} を渡すこと。</p>
     */
    private static Set<Long> collectRoleOnlyTeamIds(Set<ScopeKey> directScopes, Map<ScopeKey, String> userRoleByScope,
                                                    List<MembershipScopeRoleProjection> membershipRoleKinds) {
        Set<Long> roleTeams = new HashSet<>();
        for (Map.Entry<ScopeKey, String> e : userRoleByScope.entrySet()) {
            ScopeKey s = e.getKey();
            if ("TEAM".equals(s.scopeType()) && s.scopeId() != null && directScopes.contains(s)
                    && ("ADMIN".equals(e.getValue()) || "DEPUTY_ADMIN".equals(e.getValue()))) {
                roleTeams.add(s.scopeId());
            }
        }
        if (roleTeams.isEmpty()) {
            return Set.of();
        }
        for (MembershipScopeRoleProjection m : membershipRoleKinds) {
            if (m.getScopeType() != null && "TEAM".equals(m.getScopeType().name()) && m.getScopeId() != null) {
                roleTeams.remove(m.getScopeId());
            }
        }
        return roleTeams.isEmpty() ? Set.of() : Set.copyOf(roleTeams);
    }

    /**
     * 閲覧者のロールが既に MEMBER 以上の TEAM スコープを除いた集合を返す（CMP-261124-0159・F00 §20.7）。
     *
     * <p>親チーム上限はロールが MEMBER 未満のときだけ発動する（{@link UserScopeRoleSnapshot#isBeyondMembersOnlyTeamCap}）。
     * MEMBER 以上のチームを非公開か問い合わせても判定結果は変わらないため、問い合わせ対象から外す。
     * 委任役割でロールを MEMBER 未満へ差し替える経路は、差し替え時に
     * {@link #supplementMembersOnlyTeamCapForRoleOverride} で外したチームを引き直す。</p>
     */
    private static Set<ScopeKey> excludeTeamsWithMemberOrAbove(Set<ScopeKey> directScopes,
                                                               Map<ScopeKey, String> roleByScope,
                                                               Set<Long> roleOnlyTeamIds) {
        Set<ScopeKey> result = new HashSet<>();
        for (ScopeKey s : directScopes) {
            String role = roleByScope.get(s);
            // 在籍の無いロールだけのチーム（PR-SA）は上限が発動し得るため問い合わせに載せる
            if ("TEAM".equals(s.scopeType()) && role != null && RolePriority.isAtLeast(role, "MEMBER")
                    && !roleOnlyTeamIds.contains(s.scopeId())) {
                continue;
            }
            result.add(s);
        }
        return result;
    }

    /**
     * 委任役割（{@code canViewDelegated} 系）で所有スコープのロールを差し替えたスナップショットに、
     * 親チーム上限の判定材料を補う（CMP-261124-0159・F00 §20.2）。
     *
     * <p>{@link #snapshotForUser} は閲覧者本人が MEMBER 以上の TEAM を非公開か問い合わせない。委任役割が MEMBER 未満で
     * 本人のロールが MEMBER 以上だったチームは非公開か未確認のため、ここで当該チームだけを 1 本で引き直して集合に足す。
     * それ以外（本人も MEMBER 未満＝既に問い合わせ済み・委任役割が MEMBER 以上・TEAM 以外・SystemAdmin）は問い合わせない。</p>
     *
     * @param original      本人のスナップショット（差し替え前）
     * @param delegated     委任役割へ差し替えたスナップショット
     * @param scope         差し替えたスコープ
     * @param delegatedRole 委任役割
     * @return 親チーム上限の判定材料を補ったスナップショット
     */
    public UserScopeRoleSnapshot supplementMembersOnlyTeamCapForRoleOverride(UserScopeRoleSnapshot original,
                                                                        UserScopeRoleSnapshot delegated,
                                                                        ScopeKey scope, String delegatedRole) {
        if (original.isSystemAdmin() || scope == null || scope.scopeId() == null
                || !"TEAM".equals(scope.scopeType())
                || (delegatedRole != null && RolePriority.isAtLeast(delegatedRole, "MEMBER"))) {
            return delegated;
        }
        String originalRole = original.roleByScope().get(scope);
        if (originalRole == null || !RolePriority.isAtLeast(originalRole, "MEMBER")
                || original.roleOnlyTeamIds().contains(scope.scopeId())) {
            // 本人が MEMBER 未満、または在籍の無いロールだけ（PR-SA）のチームは既に問い合わせ済み
            return delegated;
        }
        Set<Long> membersOnly = new HashSet<>(delegated.membersOnlyTeamIds());
        membersOnly.addAll(membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scope.scopeId())));
        return delegated.withMembersOnlyTeamIds(membersOnly);
    }

    /**
     * direct の TEAM スコープのうち非公開チームの ID を 1 本で引く（TEAM が無ければ撃たない）。
     * SystemAdmin は上限を課さないため呼ばない（§20.2 規則 6）。
     */
    private Set<Long> fetchMembersOnlyTeamIds(Set<ScopeKey> directScopes) {
        if (directScopes == null || directScopes.isEmpty()) {
            return Set.of();
        }
        Set<Long> teamIds = new HashSet<>();
        for (ScopeKey s : directScopes) {
            if ("TEAM".equals(s.scopeType()) && s.scopeId() != null) {
                teamIds.add(s.scopeId());
            }
        }
        if (teamIds.isEmpty()) {
            return Set.of();
        }
        return membersOnlyTeamQuery.findMembersOnlyTeamIds(teamIds);
    }

    /**
     * {@code descendantScopes}（ORGANIZATION スコープのみ有効）から根 ORG ID 集合を抽出する。
     * TEAM スコープが混入していても無視する（新段は ORG コンテンツ専用・G3）。
     */
    private Set<Long> collectDescendantRootOrgIds(Set<ScopeKey> descendantScopes) {
        if (descendantScopes.isEmpty()) {
            return Set.of();
        }
        Set<Long> rootOrgIds = new HashSet<>();
        for (ScopeKey s : descendantScopes) {
            if ("ORGANIZATION".equals(s.scopeType()) && s.scopeId() != null) {
                rootOrgIds.add(s.scopeId());
            }
        }
        return rootOrgIds;
    }

    /**
     * 下向き再帰メンバーシップ（根 ORG × ロール名の組）を 1 バルク SQL で取得する（フェーズ M2）。
     *
     * <p>{@code rootOrgIds} が空のときは SQL を発行しない（空 IN () 回避 / SQL 0）。
     * SUPPORTER 除外は行わない（G7）。{@code maxDepth} は M1 と同じ
     * {@link com.mannschaft.app.organization.service.OrganizationMembershipService} の上限 32 を用いる。</p>
     */
    private List<UserRoleRepository.DescendantMembershipRoleProjection> fetchDescendantMembershipRoles(
            Long userId, Set<Long> rootOrgIds) {
        if (rootOrgIds.isEmpty()) {
            return List.of();
        }
        return userRoleRepository.findDescendantMembershipRolesByOrgRoots(
                rootOrgIds, userId, ORG_DESCENDANT_MAX_DEPTH);
    }

    /**
     * 下向き再帰の<strong>所属集合</strong>を組み立てる（フェーズ M2）。
     *
     * <p>ロール名が解決できない行（{@code roles} への LEFT JOIN が null）も所属としては数える。
     * これにより CMP-017b でロール名取得を足す前と所属判定は完全に一致する。</p>
     */
    private Set<Long> resolveDescendantMembership(
            List<UserRoleRepository.DescendantMembershipRoleProjection> rows) {
        if (rows.isEmpty()) {
            return Set.of();
        }
        Set<Long> result = new HashSet<>();
        for (UserRoleRepository.DescendantMembershipRoleProjection p : rows) {
            if (p.getRootOrgId() != null) {
                result.add(p.getRootOrgId());
            }
        }
        return result;
    }

    /**
     * 下向き再帰の所属における<strong>実効ロール名</strong>マップを組み立てる（CMP-017b 三b）。
     *
     * <p>{@link #resolveDescendantMembership} が「配下に属するか（真偽）」しか返さないため、
     * {@code ORGANIZATION_AND_DESCENDANTS} 段では閲覧閾値（{@code schedules.min_view_role}）を
     * 評価する材料が無く、配下チームの SUPPORTER に組織の {@code MEMBER_PLUS} 予定が
     * 見えていた。本メソッドは<strong>同じクエリ結果</strong>からロール名を取り出すだけで、
     * SQL を 1 本も追加しない（{@code orgRoleByScope} と同じ流儀）。</p>
     *
     * <p>同一の根 ORG に複数の所属経路（複数チーム / 直属＋チーム）がある場合は
     * {@link #mergeStrongerRole} と同じ規約で<strong>最も強いロール</strong>
     * （priority の数値が最小）を採用する。配下ツリー全体に対する viewer の «立場» を
     * 1 つの値で表す以上、弱い方を採ると「別経路では MEMBER なのに閲覧できない」という
     * direct スコープ側と非対称な過小権限になるためである。</p>
     */
    private Map<Long, String> resolveDescendantRoleNames(
            List<UserRoleRepository.DescendantMembershipRoleProjection> rows) {
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new HashMap<>();
        for (UserRoleRepository.DescendantMembershipRoleProjection p : rows) {
            Long rootOrgId = p.getRootOrgId();
            String roleName = p.getRoleName();
            if (rootOrgId == null || roleName == null) {
                continue;
            }
            String existing = result.get(rootOrgId);
            if (existing == null || RolePriority.priority(roleName) < RolePriority.priority(existing)) {
                result.put(rootOrgId, roleName);
            }
        }
        return result;
    }

    /**
     * directScopes に対する直接メンバーシップ（{@code user_roles} 由来の権限ロール）の行を取得する。
     * {@code ScopeKey → roleName} マップへの変換は、role_name 解決を 1 SQL に集約する都合上
     * {@link #buildDirectRoleByScope} が後段で行う。
     *
     * <p>F00.5 §8.3 根治: ロールは次の 2 系統に分散している。</p>
     * <ul>
     *   <li><b>権限ロール</b>: {@code user_roles} 由来（ADMIN / DEPUTY_ADMIN / GUEST 等）… 本メソッド</li>
     *   <li><b>所属ロール</b>: {@code memberships.role_kind} 由来（MEMBER / SUPPORTER）…
     *       {@link #applyDirectMembershipRoleKinds} が direct ＋ 親 ORG を 1 バッチで取得してマージ</li>
     * </ul>
     *
     * <p>memberships を統合しないと、user_roles から MEMBER / SUPPORTER が削除済み
     * （{@code V60.010}）であるため、memberships 専属の MEMBER / SUPPORTER が
     * {@code roleByScope} に入らず、SCOPE_AFFILIATED / SUPPORTERS_AND_ABOVE /
     * MEMBERS_AND_ABOVE が誤って不可視になる（過小権限バグ）。</p>
     */
    private List<UserRoleProjection> fetchDirectRoles(Long userId, Set<ScopeKey> directScopes) {
        if (directScopes.isEmpty()) {
            return List.of();
        }

        Set<Long> teamIds = new HashSet<>();
        Set<Long> orgIds = new HashSet<>();
        for (ScopeKey s : directScopes) {
            if ("TEAM".equals(s.scopeType())) {
                teamIds.add(s.scopeId());
            } else if ("ORGANIZATION".equals(s.scopeType())) {
                orgIds.add(s.scopeId());
            }
        }

        // SQL A: user_roles の direct 権限ロール（A-3a の仕様）
        return userRoleRepository.findByUserIdAndScopes(userId, teamIds, orgIds);
    }

    /**
     * 親 ORG の {@code user_roles} 権限ロール行を取得する。{@code parentOrgIds} が空なら SQL 0。
     */
    private List<UserRoleProjection> fetchParentOrgRoles(Long userId, Set<Long> parentOrgIds) {
        if (parentOrgIds.isEmpty()) {
            return List.of();
        }
        return userRoleRepository.findByUserIdAndOrganizationIdIn(userId, parentOrgIds);
    }

    /**
     * direct / 親 ORG 双方の {@code user_roles} 行から role_id を集約する。
     * roles マスタへの照会を 1 SQL に保つための合流点（CMP-017b）。
     */
    private Set<Long> collectRoleIds(
            List<UserRoleProjection> directRoles, List<UserRoleProjection> orgRoles) {
        Set<Long> roleIds = new HashSet<>();
        for (UserRoleProjection p : directRoles) {
            if (p.getRoleId() != null) {
                roleIds.add(p.getRoleId());
            }
        }
        for (UserRoleProjection p : orgRoles) {
            if (p.getRoleId() != null) {
                roleIds.add(p.getRoleId());
            }
        }
        return roleIds;
    }

    /**
     * direct スコープの {@code user_roles} 行から {@code ScopeKey → roleName} マップを構築する。
     * role_name が解決できない行は不整合（FK 違反）として fail-closed でスキップする。
     */
    private Map<ScopeKey, String> buildDirectRoleByScope(
            List<UserRoleProjection> directRoles, Map<Long, String> roleIdToName) {
        Map<ScopeKey, String> result = new HashMap<>();
        for (UserRoleProjection p : directRoles) {
            String roleName = roleIdToName.get(p.getRoleId());
            if (roleName == null) {
                continue;
            }
            if (p.getTeamId() != null) {
                mergeStrongerRole(result, new ScopeKey("TEAM", p.getTeamId()), roleName);
            } else if (p.getOrganizationId() != null) {
                mergeStrongerRole(result, new ScopeKey("ORGANIZATION", p.getOrganizationId()), roleName);
            }
        }
        return result;
    }

    /**
     * memberships の所属ロール（MEMBER / SUPPORTER）を「direct スコープ ＋ 親 ORG」まとめて
     * <b>1 バッチ（1 SQL）</b>で取得する（F00.5 §8.3 / SQL 数回帰根治）。
     *
     * <p>direct 解決（{@link #resolveDirectMembership}）と org 解決
     * （{@link #resolveOrgMembership}）で個別に {@code findActiveRoleKindsByUserAndScopes} を
     * 引くと snapshot あたり 2 SQL に増え、結合テストの SQL 数番人が回帰検知する。
     * そのため direct teamIds / direct orgIds / 親 orgIds を 1 つの IN 句に集約して
     * 1 回だけクエリし、結果（projection リスト）を呼び出し側で direct / org へ振り分ける。
     * scope ごとのループ内クエリ（N+1）は一切発生しない。</p>
     *
     * @param userId       対象ユーザー
     * @param direct       direct スコープ（TEAM / ORGANIZATION）
     * @param parentOrgIds 親 ORG ID 集合
     * @return projection リスト（direct / 親 ORG 双方の MEMBER / SUPPORTER 行）。空集合 IN () を
     *         避けるため、対象スコープが皆無のときは空リストを返し SQL を発行しない。
     */
    private List<MembershipScopeRoleProjection> fetchMembershipRoleKinds(
            Long userId,
            Set<ScopeKey> direct,
            Set<Long> parentOrgIds) {

        Set<Long> teamIds = new HashSet<>();
        Set<Long> orgIds = new HashSet<>();
        for (ScopeKey s : direct) {
            if ("TEAM".equals(s.scopeType())) {
                teamIds.add(s.scopeId());
            } else if ("ORGANIZATION".equals(s.scopeType())) {
                orgIds.add(s.scopeId());
            }
        }
        // 親 ORG も同じ ORGANIZATION IN 句に合流させ、membership クエリを 1 回に統合する。
        orgIds.addAll(parentOrgIds);

        if (teamIds.isEmpty() && orgIds.isEmpty()) {
            return List.of();
        }

        // snapshot あたり唯一の membership クエリ。空集合 IN () 回避のため上で早期 return 済み。
        return membershipRepository.findActiveRoleKindsByUserAndScopes(userId, teamIds, orgIds);
    }

    /**
     * {@link #fetchMembershipRoleKinds} の結果から、<b>direct スコープに該当する</b>
     * MEMBER / SUPPORTER のみを {@code roleByScope} へマージする（F00.5 §8.3）。
     *
     * <p>親 ORG 専属の所属行は {@code roleByScope} を汚さないようここでは除外し、
     * {@link #resolveOrgMembership} 側で {@code orgMemberOf} に振り分ける。
     * これにより 1 バッチ統合後も従来と完全に同一のスナップショットを生成する。</p>
     */
    private void applyDirectMembershipRoleKinds(
            Set<ScopeKey> direct,
            List<MembershipScopeRoleProjection> membershipRoleKinds,
            Map<ScopeKey, String> roleByScope) {
        if (direct.isEmpty() || membershipRoleKinds.isEmpty()) {
            return;
        }
        for (MembershipScopeRoleProjection m : membershipRoleKinds) {
            if (m.getScopeType() == null || m.getScopeId() == null || m.getRoleKind() == null) {
                continue;
            }
            String scopeType = m.getScopeType().name(); // "TEAM" / "ORGANIZATION"
            ScopeKey scope = new ScopeKey(scopeType, m.getScopeId());
            if (!direct.contains(scope)) {
                continue; // 親 ORG 専属（direct でない）行はここでは扱わない
            }
            String roleName = m.getRoleKind().name(); // "MEMBER" / "SUPPORTER"
            mergeStrongerRole(roleByScope, scope, roleName);
        }
    }

    /**
     * 同一スコープに対し、priority がより強い（数値が小さい）ロール名を採用してマージする。
     * 既存値が無いか、新ロールの方が強ければ上書きする。
     */
    private void mergeStrongerRole(Map<ScopeKey, String> map, ScopeKey scope, String candidateRole) {
        String existing = map.get(scope);
        if (existing == null || RolePriority.priority(candidateRole) < RolePriority.priority(existing)) {
            map.put(scope, candidateRole);
        }
    }

    /**
     * roleIds から role_name を 1 SQL で解決する。空集合なら SQL を発行しない。
     */
    private Map<Long, String> resolveRoleNames(Set<Long> roleIds) {
        if (roleIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> map = new HashMap<>(roleIds.size());
        for (RoleEntity r : roleRepository.findAllById(roleIds)) {
            map.put(r.getId(), r.getName());
        }
        return map;
    }

    /**
     * 親 ORG マップから「ユーザーがメンバーである ORGANIZATION スコープ」集合を返す。
     *
     * <p>F00.5 §8.3 根治: ORGANIZATION_WIDE 判定の親 ORG 所属も、user_roles（権限ロール）に加えて
     * memberships（MEMBER / SUPPORTER）由来の所属を UNION する。これにより memberships 専属で
     * 親 ORG に所属するユーザーが ORGANIZATION_WIDE コンテンツを閲覧できなくなる過小権限バグを防ぐ。</p>
     *
     * <p>memberships 由来の所属は {@link #fetchMembershipRoleKinds} が direct ＋ 親 ORG を
     * 1 バッチで取得済みなので、本メソッドでは membership を再クエリせず、その projection リストから
     * 親 ORG に該当する ORGANIZATION 行を UNION する（SQL を増やさない）。
     * user_roles 由来の ORG 所属のみ別途 1 SQL で取得する。</p>
     */
    private Set<ScopeKey> resolveOrgMembership(
            Set<Long> parentOrgIds,
            List<UserRoleProjection> orgRoles,
            List<MembershipScopeRoleProjection> membershipRoleKinds) {
        if (parentOrgIds.isEmpty()) {
            return Set.of();
        }

        Set<ScopeKey> result = new HashSet<>();

        // user_roles 由来（ADMIN / DEPUTY_ADMIN / GUEST 等の権限ロール行）
        for (UserRoleProjection p : orgRoles) {
            if (p.getOrganizationId() != null) {
                result.add(new ScopeKey("ORGANIZATION", p.getOrganizationId()));
            }
        }

        // memberships 由来（MEMBER / SUPPORTER）。fetchMembershipRoleKinds が取得済みの
        // projection から、親 ORG に該当する ORGANIZATION 行を再クエリせず UNION する。
        for (MembershipScopeRoleProjection m : membershipRoleKinds) {
            if (m.getScopeId() != null
                    && m.getScopeType() == com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION
                    && parentOrgIds.contains(m.getScopeId())) {
                result.add(new ScopeKey("ORGANIZATION", m.getScopeId()));
            }
        }

        return result;
    }

    /**
     * 親 ORG への<strong>直接所属ロール名</strong>マップを構築する（CMP-017b）。
     *
     * <p>{@link #resolveOrgMembership} が「所属しているか（真偽）」しか返さないため、
     * F03.1 の「{@code visibility='ORGANIZATION'} のときは親組織への直接所属ロールで
     * {@code min_view_role} を評価する」を満たせなかった。本メソッドは
     * {@code orgMemberOf} と<strong>まったく同じ 2 つの取得結果</strong>
     * （{@link #fetchParentOrgRoles} の {@code user_roles} 行 ＋
     * {@link #fetchMembershipRoleKinds} の {@code memberships.role_kind} 行）から
     * ロール名を取り出すだけであり、SQL を 1 本も追加しない。</p>
     *
     * <p>同一 ORG に複数ロールがある場合は {@link #mergeStrongerRole} により
     * priority が最も強いものを採用する（direct スコープ側と同じ規約）。</p>
     */
    private Map<ScopeKey, String> resolveOrgRoleNames(
            Set<Long> parentOrgIds,
            List<UserRoleProjection> orgRoles,
            Map<Long, String> roleIdToName,
            List<MembershipScopeRoleProjection> membershipRoleKinds) {
        if (parentOrgIds.isEmpty()) {
            return Map.of();
        }

        Map<ScopeKey, String> result = new HashMap<>();

        // user_roles 由来（ADMIN / DEPUTY_ADMIN / GUEST 等）。role_name 未解決行は fail-closed でスキップ。
        for (UserRoleProjection p : orgRoles) {
            if (p.getOrganizationId() == null) {
                continue;
            }
            String roleName = roleIdToName.get(p.getRoleId());
            if (roleName == null) {
                continue;
            }
            mergeStrongerRole(result, new ScopeKey("ORGANIZATION", p.getOrganizationId()), roleName);
        }

        // memberships 由来（MEMBER / SUPPORTER）。V60.010 で user_roles から MEMBER/SUPPORTER が
        // 削除済みのため、この系統を UNION しないと親 ORG の MEMBER が閾値評価から漏れる。
        for (MembershipScopeRoleProjection m : membershipRoleKinds) {
            if (m.getScopeId() == null
                    || m.getRoleKind() == null
                    || m.getScopeType() != com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION
                    || !parentOrgIds.contains(m.getScopeId())) {
                continue;
            }
            mergeStrongerRole(result, new ScopeKey("ORGANIZATION", m.getScopeId()),
                    m.getRoleKind().name());
        }

        return result;
    }

    /**
     * CMP-028 Phase A: 閲覧者 × スコープから、<strong>行（コンテンツ）を見ずに</strong>判定できる
     * {@link StandardVisibility} の集合を返す。
     *
     * <p>SQL の {@code WHERE visibility IN (...)} 述語へ翻訳するための土台。
     * {@link AbstractContentVisibilityResolver#filterAccessible} が row ごとに
     * {@code visibleByLevel(...)} で 1 値ずつ判定するのに対し、本メソッドは
     * <strong>row を引く前に</strong>「このスコープでこの閲覧者が到達できる段」を先に求める。</p>
     *
     * <p><strong>同一意味論の担保</strong>: 新しい判定器を作らないため、判定は
     * {@link UserScopeRoleSnapshot} の同一メソッド（{@code isMemberOf} /
     * {@code hasRoleOrAbove} / {@code isMemberOfParentOrg}）を呼ぶだけで構成する。これらは
     * {@link AbstractContentVisibilityResolver#visibleByLevel} が {@code PUBLIC} /
     * {@code SCOPE_AFFILIATED} / {@code SUPPORTERS_AND_ABOVE} / {@code MEMBERS_AND_ABOVE} /
     * {@code DEPUTY_ADMINS_AND_ABOVE} / {@code ADMINS_AND_ABOVE} / {@code ORGANIZATION_WIDE}
     * を評価する際に呼ぶのと<strong>全く同じ</strong>メソッド呼び出しであるため、ラダーの意味論が
     * 二重管理にならない（判定器は F00 のまま 1 つ）。</p>
     *
     * <p><strong>AC-4（最重要）</strong>: 行を見ないと決まらない値
     * （{@link StandardVisibility#PRIVATE} / {@link StandardVisibility#FOLLOWERS_ONLY} /
     * {@link StandardVisibility#CUSTOM_TEMPLATE} / {@link StandardVisibility#CUSTOM}）は
     * <strong>この集合に含めない</strong>。含めると SQL 述語が誤って広がり認可の穴になる。</p>
     *
     * <p><strong>設計上の除外</strong>: {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS}
     * （下向き再帰）は本戦役の対象 6 経路のいずれにも使われないことが実測済みのため、対応する
     * {@code descendantScopes} を集計しない。将来この段を必要とする経路が現れた場合は
     * 本メソッドの拡張（{@code descendantScopes} を渡すオーバーロード追加）で対応する。</p>
     *
     * <p><strong>fail-closed（AC-2）</strong>: {@code viewerUserId == null}（未認証）では
     * {@link MembershipBatchQueryService#snapshotForUser} が {@link UserScopeRoleSnapshot#empty()}
     * を返すため、{@code isMemberOf} 等はすべて {@code false} になり、{@code PUBLIC} のみが返る。</p>
     *
     * <p><strong>SystemAdmin</strong>: {@link UserScopeRoleSnapshot} の各判定メソッドは
     * {@code systemAdmin} を内部で先頭バイパスしているため、SystemAdmin では
     * {@code ORGANIZATION_WIDE} を含む全段が自然に {@code true} になる（本メソッド側での
     * 特別扱いは不要）。</p>
     *
     * <p><strong>scopeType の型（設計判断）</strong>: 引数は {@link ScopeKey#scopeType()} と同じ
     * 生文字列を受け取る（{@code membership.domain.ScopeType} の 2 値 {@code TEAM}/{@code ORGANIZATION}
     * には絞らない）。理由: 呼び出し元の機能スコープ列挙（例:
     * {@code ActivityScopeType.COMMITTEE}）には F00 のメンバーシップ解決対象外の値が存在し、
     * これを排除せず素通しすることで「対応スコープ以外は自動的に fail-closed（{@code PUBLIC} のみ）
     * になる」という既存 Resolver の挙動（{@code ActivityResultVisibilityResolver} の
     * javadoc「COMMITTEE はメンバーシップ解決対象外」）と完全に一致させられる。
     * {@link MembershipBatchQueryService} 内部の {@code fetchDirectRoles} 等は
     * {@code "TEAM"}/{@code "ORGANIZATION"} 以外の scopeType を単に無視するため、
     * 未対応スコープでも例外を投げず自然に {@code PUBLIC} のみへ縮退する。</p>
     *
     * @param refType      対象の reference_type（現時点ではラダー計算に使わない。将来の
     *                     メトリクス・監査ログ連携や、reference_type 固有の追加軸拡張のための予約引数）
     * @param scopeType    スコープ種別文字列（{@code "TEAM"} / {@code "ORGANIZATION"} 等。
     *                     未対応値は自動的に fail-closed）
     * @param scopeId      スコープ ID
     * @param viewerUserId 閲覧者 userId（{@code null} 可、未認証）
     * @return 行に依存せず判定できる {@link StandardVisibility} の集合（常に {@code PUBLIC} を含む）
     */
    public Set<StandardVisibility> resolveVisibleLevels(
            ReferenceType refType, String scopeType, Long scopeId, Long viewerUserId) {
        ScopeKey scope = new ScopeKey(scopeType, scopeId);
        UserScopeRoleSnapshot snapshot = snapshotForUser(viewerUserId, Set.of(scope), Set.of(scope));
        return resolveVisibleLevels(scope, snapshot);
    }

    /**
     * {@link #resolveVisibleLevels(ReferenceType, String, Long, Long)} の snapshot 版。
     *
     * <p>呼び出し元が既に {@link UserScopeRoleSnapshot} を保持している場合
     * （例: 同一リクエスト内で {@code isSystemAdmin()} 等を別途参照する必要がある場合）に、
     * SQL を再発行せず同じ snapshot から可視レベル集合を導出するために公開する。
     * 純メモリ計算のみで DB アクセスは行わない。</p>
     *
     * @param scope    対象スコープ
     * @param snapshot 事前に構築済みの {@link UserScopeRoleSnapshot}
     * @return 行に依存せず判定できる {@link StandardVisibility} の集合（常に {@code PUBLIC} を含む）
     */
    public Set<StandardVisibility> resolveVisibleLevels(ScopeKey scope, UserScopeRoleSnapshot snapshot) {
        Set<StandardVisibility> result = new HashSet<>();
        result.add(StandardVisibility.PUBLIC);
        if (snapshot.isMemberOf(scope)) {
            result.add(StandardVisibility.SCOPE_AFFILIATED);
        }
        if (snapshot.hasRoleOrAbove(scope, "SUPPORTER")) {
            result.add(StandardVisibility.SUPPORTERS_AND_ABOVE);
        }
        if (snapshot.hasRoleOrAbove(scope, "MEMBER")) {
            result.add(StandardVisibility.MEMBERS_AND_ABOVE);
        }
        if (snapshot.hasRoleOrAbove(scope, "DEPUTY_ADMIN")) {
            result.add(StandardVisibility.DEPUTY_ADMINS_AND_ABOVE);
        }
        if (snapshot.hasRoleOrAbove(scope, "ADMIN")) {
            result.add(StandardVisibility.ADMINS_AND_ABOVE);
        }
        if (snapshot.isMemberOfParentOrg(scope)) {
            result.add(StandardVisibility.ORGANIZATION_WIDE);
        }
        return Set.copyOf(result);
    }

    /** 親 ORG マップ（スコープ → 親組織 ID 集合）の全値を 1 つの集合へ平坦化する。 */
    private static Set<Long> flattenOrgIds(Map<ScopeKey, Set<Long>> parentOrgs) {
        Set<Long> ids = new HashSet<>();
        for (Set<Long> orgIds : parentOrgs.values()) {
            ids.addAll(orgIds);
        }
        return ids;
    }

    /**
     * 親 ORG マップから「非アクティブな組織 ID」集合を返す（§11.6）。
     *
     * <p>現状 {@code organizations} テーブルに SUSPENDED 列は無く、
     * {@code deleted_at IS NOT NULL}（論理削除済）のみが「非アクティブ」となる。
     * SUSPENDED 概念が DB に追加されたら、{@code OrganizationRepository.findInactiveIdsByIdIn}
     * のクエリ側で OR 条件を追加すれば本サービスは無改修で追従する。</p>
     */
    private Set<Long> resolveInactiveParentOrgs(Map<ScopeKey, Set<Long>> parentOrgs) {
        if (parentOrgs.isEmpty()) {
            return Set.of();
        }
        Set<Long> parentOrgIds = flattenOrgIds(parentOrgs);
        if (parentOrgIds.isEmpty()) {
            return Set.of();
        }
        List<Long> inactive = organizationRepository.findInactiveIdsByIdIn(parentOrgIds);
        if (inactive.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(inactive);
    }
}
