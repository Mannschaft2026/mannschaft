package com.mannschaft.app.organization.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.query.MemberQueryDispatcher;
import com.mannschaft.app.membership.query.ScopeMemberCountSql;
import com.mannschaft.app.membership.service.ScopeMemberCalendarSettingService;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.dto.OrgAllMembersResponse;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import com.mannschaft.app.team.repository.TeamOrgMembershipRepository;
import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 組織のメンバー・フォロー・所属チーム管理を担当するサービス。
 *
 * <p>{@link OrganizationService} ファサードから委譲される。
 * メンバー一覧取得（{@link MemberQueryDispatcher} 経由）・フォロー（SUPPORTER 入会）・
 * フォロー解除・所属チーム一覧・配下全メンバー取得を提供する。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class OrganizationMembershipService {

    private final OrganizationRepository organizationRepository;
    private final TeamRepository teamRepository;
    private final TeamOrgMembershipRepository teamOrgMembershipRepository;
    private final UserRoleRepository userRoleRepository;
    private final RoleRepository roleRepository;
    private final UserRepository userRepository;
    private final MemberQueryDispatcher memberQueryDispatcher;
    private final ScopeMemberCalendarSettingService scopeMemberCalendarSettingService;
    private final MembershipService membershipService;
    private final MembershipRepository membershipRepository;
    private final MediaUrlResolver mediaUrlResolver;

    /**
     * 組織配信の再帰的配下解決における再帰展開の最大深さ（サイクル防止上限・フェーズM1）。
     *
     * <p>{@code organizations.parent_organization_id} 隣接リストを {@code WITH RECURSIVE} で辿る際の
     * depth カウンタ上限。組織ネストが 32 段を超えることは現実的に想定されず、万一サイクルが
     * 混入していても本上限で確実に停止する（無限ループ防止）。</p>
     */
    static final int MAX_ORG_DESCENDANT_DEPTH = 32;

    /**
     * 組織のメンバー一覧を取得する。
     *
     * <p>F00.5 Phase 3: MemberQueryDispatcher 経由で memberships + user_roles を統合参照する。</p>
     */
    public PagedResponse<MemberResponse> getMembers(Long orgId, Pageable pageable) {
        findOrganizationOrThrow(orgId);

        // F00.5 Phase 3: MemberQueryDispatcher 経由で memberships 参照に完全切替
        //
        // CMP-261103-1225: 是正前は queryMembers で組織の全員を実体化し（ユーザー 1 人ごとに users を引く N+1）、
        // 全員ぶんの色解決まで済ませてから subList でページを切り出していた。1 ページ取るたびに
        // 組織全員ぶんの処理が走る。TeamService#getMembers（CMP-260910-1555）と同じ形に揃え、
        // 軽い行（userId・ロール・joinedAt のみ）を queryMemberIdentities で全件そろえてページ位置で切り出し、
        // 表示名・アバターは hydrate で 1 クエリ、色解決もページ内のユーザーに限定する。
        // 重複排除（OQ-2 優先度）・並び順・総件数・退会者の扱い（行は残し表示名は null）は不変。
        var identities = memberQueryDispatcher.queryMemberIdentities(orgId, ScopeType.ORGANIZATION, null);
        long totalElements = identities.size();
        int page = pageable.isPaged() ? pageable.getPageNumber() : 0;
        int size = pageable.isPaged() ? pageable.getPageSize() : (int) totalElements;
        int fromIndex = page * size;
        int toIndex = Math.min(fromIndex + size, identities.size());
        var memberDtos = memberQueryDispatcher.hydrate(
                fromIndex >= identities.size() ? List.of() : identities.subList(fromIndex, toIndex));
        var colorsByUserId = scopeMemberCalendarSettingService.resolveColors(
                ScopeType.ORGANIZATION, orgId, memberDtos.stream().map(dto -> dto.userId()).toList());

        List<MemberResponse> pagedData = memberDtos.stream()
                .map(dto -> new MemberResponse(
                        dto.userId(),
                        dto.displayName(),
                        dto.avatarUrl(),
                        dto.roleName(),
                        dto.joinedAt(),
                        colorsByUserId.get(dto.userId())))
                .toList();

        int totalPages = size == 0 ? 1 : (int) Math.ceil((double) totalElements / size);

        var meta = new PagedResponse.PageMeta(totalElements, page, size, totalPages);
        return PagedResponse.of(pagedData, meta);
    }

    /**
     * 組織のフォローを解除する。
     *
     * <p>F00.5 Phase 5: memberships への退会処理に切替。MembershipService.leave() 経由で
     * 退会履歴・イベント発火を一本化する。</p>
     */
    @Transactional
    public void unfollowOrganization(Long userId, Long orgId) {
        findOrganizationOrThrow(orgId);

        // F00.5 Phase 5: memberships から SUPPORTER として退会
        Optional<MembershipEntity> active = membershipRepository.findActiveByUserAndScope(
                userId, ScopeType.ORGANIZATION, orgId);
        if (active.isPresent()) {
            MembershipLeaveRequest leaveReq = new MembershipLeaveRequest();
            leaveReq.setLeaveReason(LeaveReason.SELF);
            membershipService.leave(active.get().getId(), leaveReq);
        }
        log.info("組織フォロー解除完了: userId={}, orgId={}", userId, orgId);
    }

    /**
     * 組織に所属するチーム一覧を取得する（team_org_memberships.status = ACTIVE）。
     *
     * <p>F01.2.1 4-B: 各チームの {@code group_id} も返す（応答への変換・実効グループの判定・絞り込みは
     * {@link OrgTeamListService} が行う）。SQL は組織・加盟・チーム・人数の各 1 本で、チーム数に比例して増えない
     * （AC-G129。従来はチームごとに 2 本ずつ発行していた）。</p>
     */
    public List<OrgTeamMembershipView> getTeams(Long orgId) {
        findOrganizationOrThrow(orgId);
        List<TeamOrgMembershipEntity> memberships =
                teamOrgMembershipRepository.findByOrganizationIdAndStatus(orgId, TeamOrgMembershipEntity.Status.ACTIVE);
        if (memberships.isEmpty()) {
            return List.of();
        }
        List<Long> teamIds = memberships.stream().map(TeamOrgMembershipEntity::getTeamId).toList();
        Map<Long, TeamEntity> teams = new HashMap<>();
        teamRepository.findAllById(teamIds).forEach(t -> teams.put(t.getId(), t));
        Map<Long, Long> memberCounts = ScopeMemberCountSql.toCountMap(
                organizationRepository.countLiveAffiliatedTeamMembersByScopeIds(teamIds));

        List<OrgTeamMembershipView> result = new ArrayList<>(memberships.size());
        for (TeamOrgMembershipEntity m : memberships) {
            Long teamId = m.getTeamId();
            TeamEntity team = teams.get(teamId);
            if (team == null) {
                continue;
            }
            result.add(new OrgTeamMembershipView(
                    teamId,
                    team.getSlug(),
                    team.getName(),
                    team.getVisibility().name(),
                    memberCounts.getOrDefault(team.getId(), 0L).intValue(),
                    m.getGroupId()));
        }
        return result;
    }

    /**
     * 組織配下の全メンバーを取得する。
     * scope: ORGANIZATION=直属のみ / TEAM=チームメンバーのみ / INDIVIDUAL=全員
     */
    // TODO: OrganizationドメインとAuthドメイン・Roleドメイン・Teamドメインをまたいでいる。将来はMemberQueryServiceで分離予定
    public List<OrgAllMembersResponse> getAllMembers(Long orgId, String scope) {
        OrganizationEntity org = findOrganizationOrThrow(orgId);
        boolean includeDirect = "ORGANIZATION".equals(scope) || "INDIVIDUAL".equals(scope);
        boolean includeTeams = "TEAM".equals(scope) || "INDIVIDUAL".equals(scope);

        // CMP-261103-1225: 是正前は直属・傘下チームの 1 人ごとに users と roles を、チームごとに teams と
        // user_roles を引いており、SQL 数が人数とチーム数に比例していた。取得対象をまとめて IN で引き、
        // Map で引き当てる。行の並び（直属 → 加盟の並び順でチームごと → チーム内は行 ID 順）と、
        // 退会者（users の @SQLRestriction で返らない）・論理削除済みチーム（teams の @SQLRestriction で返らない）を
        // 行ごと除外する扱いは是正前と同じ。同一ユーザーが直属と複数チームに属する場合も、是正前と同じく
        // 所属ごとに 1 行ずつ返す（重複を畳まない）。
        List<UserRoleEntity> directRoles = includeDirect
                ? userRoleRepository.findByOrganizationId(orgId, Pageable.unpaged()).getContent()
                : List.of();

        List<TeamOrgMembershipEntity> links = includeTeams
                ? teamOrgMembershipRepository.findByOrganizationIdAndStatus(orgId, TeamOrgMembershipEntity.Status.ACTIVE)
                : List.of();
        // 加盟の並び順どおりのチーム ID（所属元の ID・引き当てのキーにもこれを使う）
        List<Long> linkedTeamIds = new ArrayList<>(links.size());
        for (TeamOrgMembershipEntity membership : links) {
            linkedTeamIds.add(membership.getTeamId());
        }
        Set<Long> distinctTeamIds = new LinkedHashSet<>(linkedTeamIds);
        distinctTeamIds.remove(null);
        Map<Long, TeamEntity> teamsById = new HashMap<>();
        if (!distinctTeamIds.isEmpty()) {
            for (TeamEntity team : teamRepository.findAllById(distinctTeamIds)) {
                teamsById.put(team.getId(), team);
            }
        }
        Map<Long, List<UserRoleEntity>> teamRolesByTeamId = new HashMap<>();
        if (!teamsById.isEmpty()) {
            for (UserRoleEntity ur : userRoleRepository.findByTeamIdInOrderByTeamIdAscIdAsc(
                    List.copyOf(teamsById.keySet()))) {
                teamRolesByTeamId.computeIfAbsent(ur.getTeamId(), k -> new ArrayList<>()).add(ur);
            }
        }

        // 応答の並び（直属 → 加盟の並び順でチームごと）に、行と所属元をそろえて並べる。
        // teams に返らないチーム（論理削除済み等）は是正前と同じく飛ばす
        List<UserRoleEntity> rows = new ArrayList<>(directRoles);
        List<OrgAllMembersResponse.MemberOf> rowScopes = new ArrayList<>(directRoles.size());
        OrgAllMembersResponse.MemberOf orgScope =
                new OrgAllMembersResponse.MemberOf("ORGANIZATION", org.getId(), org.getName());
        for (int i = 0; i < directRoles.size(); i++) {
            rowScopes.add(orgScope);
        }
        for (Long teamId : linkedTeamIds) {
            TeamEntity team = teamsById.get(teamId);
            if (team == null) {
                continue;
            }
            OrgAllMembersResponse.MemberOf teamScope =
                    new OrgAllMembersResponse.MemberOf("TEAM", teamId, team.getName());
            for (UserRoleEntity ur : teamRolesByTeamId.getOrDefault(teamId, List.of())) {
                rows.add(ur);
                rowScopes.add(teamScope);
            }
        }

        // 全行が参照するユーザーとロールを、それぞれ 1 クエリで引く
        Set<Long> userIds = new LinkedHashSet<>();
        Set<Long> roleIds = new LinkedHashSet<>();
        for (UserRoleEntity ur : rows) {
            userIds.add(ur.getUserId());
            roleIds.add(ur.getRoleId());
        }
        userIds.remove(null);
        roleIds.remove(null);
        Map<Long, UserEntity> usersById = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (UserEntity user : userRepository.findAllById(userIds)) {
                usersById.put(user.getId(), user);
            }
        }
        Map<Long, String> roleNamesById = new HashMap<>();
        if (!roleIds.isEmpty()) {
            for (RoleEntity role : roleRepository.findAllById(roleIds)) {
                roleNamesById.put(role.getId(), role.getName());
            }
        }

        List<OrgAllMembersResponse> result = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            UserRoleEntity ur = rows.get(i);
            Long userId = ur.getUserId();
            UserEntity user = usersById.get(userId);
            if (user == null) {
                continue; // 退会者等（users の @SQLRestriction で返らない）は是正前と同じく行ごと除外
            }
            result.add(new OrgAllMembersResponse(
                    userId,
                    user.getLastName() + " " + user.getFirstName(),
                    // 画像 URL 根治 Phase 2: 生 R2 キーを署名付き表示 URL へ解決
                    mediaUrlResolver.resolve(user.getAvatarUrl()),
                    rowScopes.get(i),
                    roleNamesById.get(ur.getRoleId())));
        }
        return result;
    }

    /**
     * 組織スコープ配信の宛先ユーザーIDリストを解決する（(B) 組織→参加チーム配信 案C フェーズA 隊A 公開ラッパー）。
     *
     * <p>「直属メンバー ∪ 配下参加チーム(ACTIVE)のメンバー」を {@code DISTINCT user_id} で返す。
     * SUPPORTER（応援者）は {@code includeSupporters=false} のとき既定で除外し、
     * {@code true} のとき含める。</p>
     *
     * <p><b>フェーズM1（組織配信の再帰的配下解決）</b>: 組織はネストする
     * （{@code organizations.parent_organization_id} 隣接リスト）。従来の 1 段展開では
     * ネスト組織の末端参加チームに配信が届かなかった（root 組織配信が 0 件になる根因）。
     * 本ラッパは {@link UserRoleRepository#findDistributionUserIdsForOrganizationRecursive(Long, boolean, int)}
     * を呼び、対象組織を根とした<b>全子孫組織ツリー</b>（depth 上限 {@value #MAX_ORG_DESCENDANT_DEPTH}）へ
     * 再帰展開する。挙動差は「配下組織展開が 1 段 → 全子孫」のみで、SUPPORTER 除外・退会除外・
     * DISTINCT 等のセマンティクスは従来と同一。判定ロジックの詳細は
     * {@link UserRoleRepository#findDistributionUserIdsForOrganizationRecursive(Long, boolean, int)} 参照。</p>
     *
     * <p><b>越境是正の窓口</b>: schedule/survey 等の他ドメインからはこのメソッドを呼び、
     * {@code team_org_memberships} / {@code memberships} を直接参照させない。
     * クエリ本体は SQL 局所性のため {@link UserRoleRepository} に置いている。</p>
     *
     * @param orgId             組織 ID（存在しない場合は {@link OrgErrorCode#ORG_001}）
     * @param includeSupporters true=応援者も含める / false=応援者を除外する
     * @return 配信対象ユーザー ID リスト（重複なし・在籍中のアクティブユーザーのみ）
     */
    public List<Long> resolveOrgDistributionUserIds(Long orgId, boolean includeSupporters) {
        findOrganizationOrThrow(orgId); // 組織存在チェック（不在なら ORG_001）
        return userRoleRepository.findDistributionUserIdsForOrganizationRecursive(
                orgId, includeSupporters, MAX_ORG_DESCENDANT_DEPTH);
    }

    /**
     * 指定ユーザーが「対象組織を根とした再帰的配下組織ツリー」の母集団に属するかを判定する
     * （フェーズM1: 可視性 / 回答可否の universe 再帰化・公開ラッパー）。
     *
     * <p>{@link #resolveOrgDistributionUserIds(Long, boolean)} と同一の org_tree
     * （対象組織を根とした全子孫組織ツリー・depth 上限 {@value #MAX_ORG_DESCENDANT_DEPTH}）を共有し、
     * 特定ユーザーが「直属（全子孫組織）∪ 配下チーム(ACTIVE)」に含まれるかを単発 EXISTS で判定する。
     * 配信母集団全件を取得して contains するよりコストが小さい。</p>
     *
     * <p><b>SUPPORTER 除外は行わない</b>（G7: 可視性新段は所属軸であり SUPPORTER を含む）。
     * これは「組織 ALL アンケートを閲覧・回答してよいか」という所属判定であり、
     * 配信トグル（includeSupporters）とは別の軸である。</p>
     *
     * <p><b>越境是正の窓口</b>: schedule/survey 等の他ドメインからはこのメソッドを呼び、
     * {@code organizations} / {@code team_org_memberships} を直接参照させない。</p>
     *
     * @param orgId  母集団の根となる組織 ID
     * @param userId 判定対象ユーザー ID（null の場合は false）
     * @return ユーザーが配下ツリーの「直属 ∪ 配下チーム」に含まれるなら true
     */
    public boolean isUserInOrgDistributionUniverse(Long orgId, Long userId) {
        if (userId == null) {
            return false;
        }
        return userRoleRepository.existsUserInOrganizationDescendants(
                orgId, userId, MAX_ORG_DESCENDANT_DEPTH);
    }

    /**
     * 指定ユーザーが「対象組織を根とした再帰的配下ツリー」の<b>応答母集団</b>（純 SUPPORTER 除外版）
     * に属するかを判定する（欠陥Z 根治: 組織発コンテンツの応答・要対応集計の認可・公開ラッパー）。
     *
     * <p>{@link #isUserInOrgDistributionUniverse(Long, Long)} が<b>所属軸</b>（SUPPORTER 含む・可視性判定向け）
     * であるのに対し、本メソッドは<b>回答可否軸</b>であり、マスター御裁可②に従って純 SUPPORTER
     * （配下に所属しても MEMBER でない者）を除外する。別スコープで MEMBER を持つ者は MEMBER 優先で残る。
     * SUPPORTER 除外規約は {@link #resolveOrgDistributionUserIds(Long, boolean)} に
     * {@code includeSupporters=false} を渡したときと同一（{@code memberships.role_kind} 軸・MEMBER 優先）。</p>
     *
     * <p><b>越境是正の窓口</b>: schedule/survey/common(AccessControlService) 等の他ドメインからは
     * このメソッドを呼び、{@code organizations} / {@code team_org_memberships} / {@code memberships} を
     * 直接参照させない。クエリ本体は SQL 局所性のため
     * {@link UserRoleRepository#existsActiveMemberInOrganizationDescendants(Long, Long, int)} に置いている。</p>
     *
     * @param orgId  母集団の根となる組織 ID
     * @param userId 判定対象ユーザー ID（null の場合は false）
     * @return ユーザーが配下ツリーの「直属 ∪ 配下チーム」に属し、かつ純 SUPPORTER でないなら true
     */
    public boolean isActiveMemberInOrgDistributionUniverse(Long orgId, Long userId) {
        if (userId == null) {
            return false;
        }
        return userRoleRepository.existsActiveMemberInOrganizationDescendants(
                orgId, userId, MAX_ORG_DESCENDANT_DEPTH);
    }

    /**
     * 指定ユーザーが「対象組織を根とした再帰的配下ツリー」の<b>配信母集団</b>
     * （コンテンツの {@code includeSupporters} トグル準拠）に属するかを判定する
     * （配信＝受信権 統一・通知/閲覧/回答の 3 関所を母集団へ揃える公開ラッパー）。
     *
     * <p>{@link #isUserInOrgDistributionUniverse(Long, Long)}（SUPPORTER 一律含む・所属軸）や
     * {@link #isActiveMemberInOrgDistributionUniverse(Long, Long)}（純 SUPPORTER 一律除外・固定）と異なり、
     * <b>呼び出し側が渡す {@code includeSupporters} トグルに従って</b> SUPPORTER 除外有無を切り替える。
     * これにより {@link #resolveOrgDistributionUserIds(Long, boolean)} で実際に配信した母集団と、
     * 通知・閲覧・回答の各関所の認可母集団が完全に一致する（配信＝受信権）。</p>
     *
     * <ul>
     *   <li>{@code includeSupporters=true}（出欠/アンケのトグル ON）: 配下 SUPPORTER も母集団に含む。</li>
     *   <li>{@code includeSupporters=false}（トグル OFF）: 純 SUPPORTER を除外（MEMBER 優先）。
     *       {@link #isActiveMemberInOrgDistributionUniverse(Long, Long)} と同一セマンティクス。</li>
     * </ul>
     *
     * <p><b>越境是正の窓口</b>: schedule/survey/common(AccessControlService) 等の他ドメインからは
     * このメソッドを呼び、{@code organizations} / {@code team_org_memberships} / {@code memberships} を
     * 直接参照させない。クエリ本体は SQL 局所性のため
     * {@link UserRoleRepository#existsInOrgDistributionAudience(Long, Long, boolean, int)} に置いている。</p>
     *
     * @param orgId             母集団の根となる組織 ID
     * @param userId            判定対象ユーザー ID（null の場合は false）
     * @param includeSupporters コンテンツの配信トグル（true=配下 SUPPORTER 含む / false=純 SUPPORTER 除外）
     * @return ユーザーがトグル準拠の配信母集団に属するなら true
     */
    public boolean isInOrgDistributionAudience(Long orgId, Long userId, boolean includeSupporters) {
        if (userId == null) {
            return false;
        }
        return userRoleRepository.existsInOrgDistributionAudience(
                orgId, userId, includeSupporters, MAX_ORG_DESCENDANT_DEPTH);
    }

    /**
     * 複数組織について「指定ユーザーがトグル準拠の<b>配信母集団</b>に含まれる組織」を
     * <b>1 クエリ</b>で解決する（Issue #2782・{@link #isInOrgDistributionAudience} のバルク版）。
     *
     * <p>{@link #isInOrgDistributionAudience(Long, Long, boolean)} を組織ごとに呼ぶと
     * <b>組織の種類数に比例</b>して再帰 EXISTS が発行され、F00 可視性基盤の
     * 「追加軸はバッチ 1 本で先読みする」契約と SQL 本数上限（7 本）を破る。本メソッドは
     * 再帰 CTE に根 ID を伝播させる先例（{@code findDescendantMembershipRolesByOrgRoots}）と
     * 同じ作法で、複数根を 1 本にまとめる。</p>
     *
     * <p><b>母集団の意味論は単発版と 1 対 1 同一</b>である（純 SUPPORTER 除外は MEMBER 優先・
     * 除外の走査範囲は各根の部分木に閉じる）。同値であることは実 DB のテストで単発版と
     * 突き合わせて実証している（{@code SurveyVisibilityResolverAlwaysAudienceBatchIT} の AC-3）。</p>
     *
     * <p><b>トグルは呼び出し側で束ねること</b>: {@code includeSupporters} が異なると母集団の定義が
     * 変わるため、1 回の呼び出しで混在させられない。トグルは 2 値なので、呼び出し側が
     * {@code (組織, トグル)} をトグルでグループ化すれば発行 SQL は最大 2 本に収まる。</p>
     *
     * @param orgIds            母集団の根となる組織 ID 集合（空なら SQL を発行せず空集合を返す）
     * @param userId            判定対象ユーザー ID（null なら空集合）
     * @param includeSupporters コンテンツの配信トグル（true=配下 SUPPORTER 含む / false=純 SUPPORTER 除外）
     * @return 指定ユーザーが配信母集団に含まれる組織 ID の集合（{@code orgIds} の部分集合）
     */
    public java.util.Set<Long> resolveOrgDistributionAudienceRoots(
            java.util.Set<Long> orgIds, Long userId, boolean includeSupporters) {
        if (userId == null || orgIds == null || orgIds.isEmpty()) {
            // 空 IN () を避け、対象が無いリクエストでは SQL を一切発行しない。
            return java.util.Set.of();
        }
        return java.util.Set.copyOf(userRoleRepository.findOrgDistributionAudienceRoots(
                orgIds, userId, includeSupporters, MAX_ORG_DESCENDANT_DEPTH));
    }

    /**
     * 複数組織について、配信母集団の<b>スコープ集合</b>（根を含む全子孫組織と、その配下 ACTIVE チーム）を
     * <b>1 クエリ</b>で返す（名無しさん第1弾 CMP-261222-2300 / マスター裁定 R5）。
     *
     * <p>{@link #resolveOrgDistributionUserIds(Long, boolean)} と同じ org_tree・配下チームの定義を使う
     * （定義の正本を 1 つにする）。投稿者名の判定（{@code membership.authorship.ScopedAuthorResolver}）は、
     * 返ったスコープ集合のいずれかに memberships で在籍しているかを、まとめて 1 本で確かめる。</p>
     *
     * <p>削除済みの根組織は org_tree に入らないため、結果に現れない（呼び出し側は空集合として扱う）。</p>
     *
     * @param orgIds 根となる組織 ID 集合（空なら SQL を発行せず空マップを返す）
     * @return 根組織 ID → 配下スコープ集合（根自身を含む）
     */
    public java.util.Map<Long, OrgDistributionScopes> resolveOrgDistributionScopes(
            java.util.Collection<Long> orgIds) {
        if (orgIds == null || orgIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<Long, java.util.Set<Long>> orgs = new java.util.HashMap<>();
        java.util.Map<Long, java.util.Set<Long>> teams = new java.util.HashMap<>();
        for (OrganizationRepository.OrgDistributionScopeRow row
                : organizationRepository.findOrgDistributionScopesByRoots(orgIds, MAX_ORG_DESCENDANT_DEPTH)) {
            java.util.Map<Long, java.util.Set<Long>> target =
                    "TEAM".equals(row.getScopeType()) ? teams : orgs;
            target.computeIfAbsent(row.getRootOrgId(), k -> new java.util.HashSet<>()).add(row.getScopeId());
        }
        java.util.Map<Long, OrgDistributionScopes> result = new java.util.HashMap<>();
        java.util.Set<Long> roots = new java.util.HashSet<>(orgs.keySet());
        roots.addAll(teams.keySet());
        for (Long root : roots) {
            result.put(root, new OrgDistributionScopes(
                    java.util.Set.copyOf(orgs.getOrDefault(root, java.util.Set.of())),
                    java.util.Set.copyOf(teams.getOrDefault(root, java.util.Set.of()))));
        }
        return java.util.Map.copyOf(result);
    }

    /**
     * 組織配信母集団のスコープ集合（{@link #resolveOrgDistributionScopes(java.util.Collection)} の値）。
     *
     * @param organizationIds 根を含む全子孫組織の ID
     * @param teamIds         それらの組織の配下に ACTIVE で参加しているチームの ID
     */
    public record OrgDistributionScopes(java.util.Set<Long> organizationIds, java.util.Set<Long> teamIds) {
    }

    /**
     * 組織配信母集団を「ユーザーID → 所属配下チーム（複数）」の対応で返す
     * （出欠のチーム別内訳 by_team・組織→参加チーム配信 案C フェーズB 公開ラッパー）。
     *
     * <p>{@link #resolveOrgDistributionUserIds(Long, boolean)} と<b>同一の母集団・同一の SUPPORTER 除外規約</b>
     * （対象組織を根とした全子孫組織ツリー・depth 上限 {@value #MAX_ORG_DESCENDANT_DEPTH}）を共有しつつ、
     * DISTINCT user_id ではなく「ユーザーごとの所属チーム集合」を返す。</p>
     *
     * <ul>
     *   <li><b>組織直属メンバー</b>: {@code team_id = null} の {@link TeamRef}（チーム未所属＝組織直接メンバー枠）を
     *       そのユーザーの所属リストに含める。</li>
     *   <li><b>配下参加チーム(ACTIVE)のメンバー</b>: 所属チームごとに {@link TeamRef}(teamId, teamName) を含める。</li>
     * </ul>
     *
     * <p><b>御裁可A（全チーム計上・重複あり）</b>: 配下の複数チームに所属するユーザーは、返り値の List に
     * 複数の {@link TeamRef} を持つ。さらに組織直属かつチーム所属を兼ねるユーザーは
     * {@code team_id = null} の TeamRef とチーム TeamRef の両方を持つ。これを呼び出し側（出欠集計）が
     * 「所属全チームへ 1 票ずつ計上」する。したがって by_team 各チームの合計は配信母集団の<b>実人数以上</b>に
     * なりうる（total は実人数として別建てで算出すること）。</p>
     *
     * <p>チーム名は {@code team} ドメイン（{@link TeamRepository}）から一括解決する（N+1 回避）。
     * 論理削除済みチームは名前解決できないため除外する。{@code team_id = null} 枠の表示名は
     * 呼び出し側（i18n・F03.1）が決めるため、ここでは {@code teamName = null} のまま返す。</p>
     *
     * @param orgId             配信元となる組織 ID（存在しない場合は {@link OrgErrorCode#ORG_001}）
     * @param includeSupporters true=応援者も含める / false=応援者を除外する
     * @return userId → 所属チーム参照（複数）の Map（重複計上前提・在籍中のアクティブユーザーのみ）
     */
    public java.util.Map<Long, List<TeamRef>> resolveMemberTeams(Long orgId, boolean includeSupporters) {
        findOrganizationOrThrow(orgId); // 組織存在チェック（不在なら ORG_001）

        List<Object[]> pairs = userRoleRepository.findDistributionMemberTeamPairsForOrganizationRecursive(
                orgId, includeSupporters, MAX_ORG_DESCENDANT_DEPTH);

        // 出現したチームID（非null）の名前を team ドメインから一括解決（N+1 回避・Entity を漏らさない）。
        // teamRepository.findAllById は @SQLRestriction("deleted_at IS NULL") により論理削除済みを自動除外する。
        java.util.Set<Long> teamIds = new java.util.HashSet<>();
        for (Object[] row : pairs) {
            Long teamId = row[1] == null ? null : ((Number) row[1]).longValue();
            if (teamId != null) {
                teamIds.add(teamId);
            }
        }
        java.util.Map<Long, String> teamNameById = new java.util.HashMap<>();
        if (!teamIds.isEmpty()) {
            for (TeamEntity team : teamRepository.findAllById(teamIds)) {
                teamNameById.put(team.getId(), team.getName());
            }
        }

        java.util.Map<Long, List<TeamRef>> result = new java.util.HashMap<>();
        for (Object[] row : pairs) {
            Long userId = ((Number) row[0]).longValue();
            Long teamId = row[1] == null ? null : ((Number) row[1]).longValue();
            String teamName = teamId == null ? null : teamNameById.get(teamId);
            // 論理削除済み等で名前解決できない非null teamId はスキップ（孤児チーム計上を避ける）
            if (teamId != null && teamName == null) {
                continue;
            }
            result.computeIfAbsent(userId, k -> new ArrayList<>()).add(new TeamRef(teamId, teamName));
        }
        return result;
    }

    /**
     * 組織配信母集団におけるユーザーの所属チーム参照（出欠のチーム別内訳 by_team 用）。
     *
     * @param teamId   所属チーム ID。{@code null} の場合は「チーム未所属（組織直接メンバー）」枠を表す
     * @param teamName チーム名。{@code teamId = null}（組織直接メンバー枠）の場合は {@code null}
     */
    public record TeamRef(Long teamId, String teamName) {
    }

    private OrganizationEntity findOrganizationOrThrow(Long orgId) {
        return organizationRepository.findById(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }
}
