package com.mannschaft.app.role.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.visibility.MembershipBatchQueryService;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.organization.service.OrganizationQueryService;
import com.mannschaft.app.organization.service.OrganizationQueryService.OrganizationListItem;
import com.mannschaft.app.role.dto.MyOrganizationResponse;
import com.mannschaft.app.role.dto.MyTeamResponse;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.team.service.TeamQueryService;
import com.mannschaft.app.team.service.TeamQueryService.TeamListItem;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * マイページコントローラー。ログインユーザーが所属するチーム・組織の一覧を提供する。
 *
 * <p><b>F00.5 メンバーシップ基盤再設計に伴う所属判定の統合（#1357 同型退行の取りこぼし根治）:</b>
 * F00.5 で MEMBER / SUPPORTER の所属は {@code user_roles} から {@code memberships} へ移管された。
 * 旧実装は所属一覧を {@code user_roles} のみで列挙していたため、{@code memberships} 専属で所属する
 * （= 当該スコープに {@code user_roles} 行を持たない）ユーザーの組織・チームが API から丸ごと欠落していた。
 * 本コントローラーは所属 scopeId を「{@code user_roles} 由来 ∪ {@code memberships} 由来」の UNION で列挙し、
 * 役割名は {@link AccessControlService#resolveEffectiveRoleName} に委譲（priority 最強を採用）して根治する。</p>
 */
@RestController
@RequestMapping("/api/v1/me")
@Tag(name = "マイページ")
@RequiredArgsConstructor
public class MeController {

    private final UserRoleRepository userRoleRepository;
    private final RoleRepository roleRepository;
    private final TeamQueryService teamQueryService;
    private final TeamOrgMembershipQueryService teamOrgMembershipQueryService;
    private final OrganizationQueryService organizationQueryService;
    private final AccessControlService accessControlService;
    private final MembershipBatchQueryService membershipBatchQueryService;
    /** CMP-261124-0159 PR-ALIC-BE: 非公開チームの親チーム上限（在籍の無いロールだけのチームを一覧に出さない）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 自分が所属するチーム一覧を取得する。
     *
     * <p>所属チーム ID は {@code user_roles}（権限ロール由来）と {@code memberships}
     * （MEMBER / SUPPORTER 所属由来）の和集合で列挙する。役割名は
     * {@link AccessControlService#resolveEffectiveRoleName} で両系統を統合解決し、
     * 該当が無い場合は {@code MEMBER} にフォールバックする。</p>
     */
    @GetMapping("/teams")
    @Operation(summary = "所属チーム一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<CursorPagedResponse<MyTeamResponse>> getMyTeams(
            @RequestParam(defaultValue = "false") boolean includeArchived,
            @RequestParam(defaultValue = "50") int size) {

        Long userId = SecurityUtils.getCurrentUserId();

        // 所属チーム ID を 2 系統の和集合で列挙する（user_roles ∪ memberships）。
        // 列挙順を安定させるため LinkedHashSet を使う（user_roles 先・memberships 後で追加）。
        List<UserRoleEntity> teamRoles = userRoleRepository.findByUserIdAndTeamIdIsNotNull(userId);
        // membership 由来の所属は AccessControlService 経由で取得する
        // （他ドメインから membership.entity を直接参照しない＝D-1 境界の遵守）。
        Map<Long, LocalDateTime> teamMembershipJoinedAt =
                accessControlService.findActiveMembershipJoinedAtByScope(userId, "TEAM");

        Set<Long> teamIds = new LinkedHashSet<>();
        // joined_at は membership.joinedAt を優先し、無ければ user_role.createdAt を用いる。
        Map<Long, LocalDateTime> joinedAtByTeamId = new LinkedHashMap<>();
        for (UserRoleEntity ur : teamRoles) {
            teamIds.add(ur.getTeamId());
            joinedAtByTeamId.putIfAbsent(ur.getTeamId(), ur.getCreatedAt());
        }
        for (Map.Entry<Long, LocalDateTime> e : teamMembershipJoinedAt.entrySet()) {
            teamIds.add(e.getKey());
            // membership.joinedAt を優先（user_role.createdAt があっても上書きする）。
            joinedAtByTeamId.put(e.getKey(), e.getValue());
        }
        // CMP-261124-0159 PR-ALIC-BE（F00 §20.2 規則 9）: user_roles だけが残ったチーム（在籍を失った元管理者・GUEST）も列挙して
        // いたため、非公開チームの名前・人数・管理者の旗（canManageArchive）を返していた。親チーム上限を越えるチームを一括で 1 回判定し
        // （区分 (b)。母集団の user_roles は在籍を保証しないため SYSTEM_ADMIN も免除しない。docs/security/03 §3.6）、一覧から外す。
        // 公開側のチーム・在籍のある正式メンバー以上のチームは従来どおり（判定は非公開チーム 1 本＋在籍資格の一括取得だけ）。
        teamIds.removeAll(scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId, teamIds));

        // 親組織をバルク解決する（F01.2.1 §9.2 #7）。1 チームが複数の組織に同時加盟し得るため、
        // ACTIVE な全親組織を代表親組織（§9.3）の規則順（最初に成立した加盟 → organization_id 昇順）で取得する。
        // 各チームの先頭が代表親組織で、互換フィールド organization_id にはそれを固定して返す。
        // memberships 由来で増えたチームも含めて解決するため、和集合後の teamIds で問い合わせる（SQL は 1 本）。
        Map<Long, List<Long>> parentOrgIdsByTeamId =
                teamOrgMembershipQueryService.findOrganizationIdsInPrimaryOrderByTeamIds(teamIds);
        Set<Long> parentOrgIds = new LinkedHashSet<>();
        parentOrgIdsByTeamId.values().forEach(parentOrgIds::addAll);
        Map<Long, OrganizationListItem> parentOrgById = organizationQueryService.findListItemsByIds(parentOrgIds);
        Map<Long, TeamListItem> teamById = teamQueryService.findListItemsByIds(teamIds);
        Set<ScopeKey> teamScopes = new LinkedHashSet<>();
        for (Long teamId : teamIds) {
            teamScopes.add(new ScopeKey("TEAM", teamId));
        }
        var roleSnapshot = membershipBatchQueryService.snapshotForUser(userId, teamScopes, Set.of());
        // SYSTEM_ADMIN の snapshot はスコープロールを持たないため、既に取得した本人の
        // user_roles を使う。checkAdminOrAbove と同じ ACTIVE 利用者・対象割当・ADMIN/DEPUTY 判定。
        // ロールマスタと利用者状態は一覧全体で最大1回ずつ解決し、チームごとのSQLを増やさない。
        Set<Long> archiveManageableTeamIds = new LinkedHashSet<>();
        if (!teamRoles.isEmpty() && userRoleRepository.isActiveUser(userId)) {
            Set<Long> roleIds = new LinkedHashSet<>();
            for (UserRoleEntity assignment : teamRoles) {
                if (assignment.getRoleId() != null) {
                    roleIds.add(assignment.getRoleId());
                }
            }
            Set<Long> archiveRoleIds = new LinkedHashSet<>();
            if (!roleIds.isEmpty()) {
                for (var role : roleRepository.findAllById(roleIds)) {
                    if ("ADMIN".equals(role.getName()) || "DEPUTY_ADMIN".equals(role.getName())) {
                        archiveRoleIds.add(role.getId());
                    }
                }
            }
            for (UserRoleEntity assignment : teamRoles) {
                if (archiveRoleIds.contains(assignment.getRoleId())) {
                    archiveManageableTeamIds.add(assignment.getTeamId());
                }
            }
        }
        Map<Long, Integer> memberCountByTeamId =
                accessControlService.countActiveDistinctMembersByScopes("TEAM", teamIds);

        List<MyTeamResponse> teams = new ArrayList<>();
        for (Long teamId : teamIds) {
            TeamListItem team = teamById.get(teamId);
            if (team == null) {
                continue;
            }
            if (!includeArchived && team.archivedAt() != null) {
                continue;
            }
            String roleName = roleSnapshot.isSystemAdmin()
                    ? "SYSTEM_ADMIN"
                    : roleSnapshot.roleByScope().get(new ScopeKey("TEAM", teamId));
            if (roleName == null) {
                roleName = "MEMBER";
            }
            int memberCount = memberCountByTeamId.getOrDefault(teamId, 0);
            List<Long> parentIds = parentOrgIdsByTeamId.getOrDefault(teamId, List.of());
            List<MyTeamResponse.ParentOrganization> organizations = new ArrayList<>();
            for (Long parentId : parentIds) {
                OrganizationListItem parent = parentOrgById.get(parentId);
                // 論理削除済みの組織は一覧に出さない（@SQLRestriction により findAllById から除外される）。
                if (parent != null) {
                    organizations.add(new MyTeamResponse.ParentOrganization(
                            parent.id(), parent.slug(), parent.name()));
                }
            }
            teams.add(new MyTeamResponse(
                    team.id(),
                    team.slug(),
                    parentIds.isEmpty() ? null : parentIds.get(0),
                    organizations,
                    team.name(),
                    null,
                    team.visibility(),
                    memberCount,
                    roleName,
                    joinedAtByTeamId.get(teamId),
                    team.archivedAt() != null,
                    archiveManageableTeamIds.contains(teamId),
                    team.template()));
        }
        teams.sort(Comparator.comparing(MyTeamResponse::getJoinedAt));

        var meta = new CursorPagedResponse.CursorMeta(null, false, size);
        return ResponseEntity.ok(CursorPagedResponse.of(teams, meta));
    }

    /**
     * 自分が所属する組織一覧を取得する。
     *
     * <p>所属組織 ID は {@code user_roles}（権限ロール由来）と {@code memberships}
     * （MEMBER / SUPPORTER 所属由来）の和集合で列挙する。役割名は
     * {@link AccessControlService#resolveEffectiveRoleName} で両系統を統合解決し、
     * 該当が無い場合は {@code MEMBER} にフォールバックする。</p>
     */
    @GetMapping("/organizations")
    @Operation(summary = "所属組織一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<CursorPagedResponse<MyOrganizationResponse>> getMyOrganizations(
            @RequestParam(defaultValue = "false") boolean includeArchived,
            @RequestParam(defaultValue = "50") int size) {

        Long userId = SecurityUtils.getCurrentUserId();

        // 所属組織 ID を 2 系統の和集合で列挙する（user_roles ∪ memberships）。
        List<UserRoleEntity> orgRoles = userRoleRepository.findByUserIdAndOrganizationIdIsNotNull(userId);
        // membership 由来の所属は AccessControlService 経由で取得する（D-1 境界の遵守）。
        Map<Long, LocalDateTime> orgMembershipJoinedAt =
                accessControlService.findActiveMembershipJoinedAtByScope(userId, "ORGANIZATION");

        Set<Long> orgIds = new LinkedHashSet<>();
        Map<Long, LocalDateTime> joinedAtByOrgId = new LinkedHashMap<>();
        for (UserRoleEntity ur : orgRoles) {
            orgIds.add(ur.getOrganizationId());
            joinedAtByOrgId.putIfAbsent(ur.getOrganizationId(), ur.getCreatedAt());
        }
        for (Map.Entry<Long, LocalDateTime> e : orgMembershipJoinedAt.entrySet()) {
            orgIds.add(e.getKey());
            joinedAtByOrgId.put(e.getKey(), e.getValue());
        }

        // 組織実体・実効ロール・人数は所属全体で一括取得し、組織数に比例するSQLを避ける。
        Map<Long, OrganizationListItem> orgById = organizationQueryService.findListItemsByIds(orgIds);
        Set<ScopeKey> orgScopes = new LinkedHashSet<>();
        for (Long orgId : orgIds) {
            orgScopes.add(new ScopeKey("ORGANIZATION", orgId));
        }
        var roleSnapshot = membershipBatchQueryService.snapshotForUser(userId, orgScopes, Set.of());
        // snapshotの直接割当は利用者状態を遮断しないため、従来の単件解決と同じ条件を一度だけ判定する。
        boolean canResolveRole = roleSnapshot.isSystemAdmin() || userRoleRepository.isActiveUser(userId);
        Map<Long, Integer> memberCountByOrgId =
                accessControlService.countActiveDistinctMembersByScopes("ORGANIZATION", orgIds);

        List<MyOrganizationResponse> orgs = new ArrayList<>();
        for (Long orgId : orgIds) {
            OrganizationListItem org = orgById.get(orgId);
            if (org == null) {
                continue;
            }
            if (!includeArchived && org.archivedAt() != null) {
                continue;
            }
            String roleName = roleSnapshot.isSystemAdmin() ? "SYSTEM_ADMIN"
                    : canResolveRole ? roleSnapshot.roleByScope().get(new ScopeKey("ORGANIZATION", orgId)) : null;
            if (roleName == null) {
                roleName = "MEMBER";
            }
            int memberCount = memberCountByOrgId.getOrDefault(orgId, 0);
            orgs.add(new MyOrganizationResponse(
                    org.id(),
                    org.slug(),
                    org.name(),
                    null,
                    org.visibility(),
                    memberCount,
                    roleName,
                    joinedAtByOrgId.get(orgId),
                    org.archivedAt() != null));
        }
        orgs.sort(Comparator.comparing(MyOrganizationResponse::getJoinedAt));

        var meta = new CursorPagedResponse.CursorMeta(null, false, size);
        return ResponseEntity.ok(CursorPagedResponse.of(orgs, meta));
    }
}
