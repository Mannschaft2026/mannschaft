package com.mannschaft.app.common;

import com.mannschaft.app.auth.service.ParentalConsentService;
import com.mannschaft.app.family.service.CareLinkService;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * スコープの中身を読み取る<b>共通の門</b>（CMP-261124-0159・F00 §20.3）。
 *
 * <p>チームの公開範囲（{@code teams.visibility}）をそのチームの中身の閲覧上限とする。非公開チーム
 * （{@code MEMBERS_AND_ABOVE}）の中身はそのチームの ADMIN / DEPUTY_ADMIN / MEMBER にだけ見せ、サポーター・ゲスト・
 * 部外者・他チーム／他組織の利用者には見せない。公開側のチーム・TEAM 以外のスコープでは
 * {@link AccessControlService#checkMembership} と同じ判定（挙動不変）。</p>
 *
 * <h2>既存メソッドの組合せで作る（二つ目の判定器を作らない。精査 M-2）</h2>
 * <p>{@link AccessControlService#isMember} が真、かつ TEAM の非公開チームでは
 * {@link AccessControlService#isRegularMemberOrAbove} も真であること。SYSTEM_ADMIN は在籍確認を免除しない
 * （{@code checkMembership} と同じく在籍が無ければ拒否）が、在籍確認を通過した SYSTEM_ADMIN には親チーム上限を課さない
 * （§20.2 規則 6「各経路の結果を変えない」。CMP-261124-0159 PR-SA で門に一元化。SYSTEM_ADMIN の照会は上限に抵触したときだけ撃つ）。
 * 拒否は {@code checkMembership} の非所属拒否と同一の 403 {@code COMMON_002}（新しい拒否コードを作らない。§20.4）。</p>
 *
 * <h2>なぜ {@link AccessControlService} に足さず共通基盤の部品にするか</h2>
 * <p>{@code DefaultAccessControlService}（role ドメイン）はクラス単位の {@code @Transactional} を持つため、
 * そこへ公開メソッドを足すと、その全てが他ドメイン（membership）の Repository へ推移的に到達するトランザクション入口になる
 * （番人 D-3T の新規違反）。本部品はトランザクションを開かず、{@link AccessControlService} の既存の照会と
 * 正規の読み取り照会を組み合わせる。</p>
 *
 * <p>呼び出し側は、中身を返す読み取りに {@link #checkScopeContentAccess} 系、中身を返さない書き込みに
 * {@link #checkMembershipForWrite} を使い、{@code checkMembership} / {@code isMember} を直接呼ばない
 * （番人 {@code ScopeContentAccessGateCoverageTest}。F00 §20.5.1）。</p>
 *
 * <h2>下書きを見せる管理権限の照会（CMP-261126-2258）</h2>
 * <p>アンケート・回覧板・掲示板の「他人の下書きを見られる管理権限者か」の判定は、読み取りの {@code @Transactional}
 * 入口の内側で行われる。{@link AccessControlService} を直接呼ぶと、その入口が role ドメインの Repository へ推移的に
 * 届く（番人 D-3T の新規違反）。そこで同じ読み取り専用の認可ポートである本部品に、{@link AccessControlService} の
 * 既存の照会をそのまま委譲する {@link #isScopeAdminOrAbove} / {@link #hasScopeAdminOrPermission} /
 * {@link #findScopeAdminOrAboveScopeIds} を置き、各ドメインはここを経由する。判定は委譲先と同一で
 * （SYSTEM_ADMIN を特別扱いしない点も同じ）、新しい判定器は作らない。ただし {@link #isScopeAdminOrAbove} /
 * {@link #isScopeAdmin} / {@link #hasScopeAdminOrPermission} は、TEAM の非公開チームでは親チーム上限を AND する
 * （在籍を失って {@code user_roles} のロールだけが残った元管理者を管理者扱いしない。CMP-261124-0159 PR-SA）。</p>
 *
 * <h2>対象者の在籍の照会（CMP-261205-2114）</h2>
 * <p>{@link #isActiveRegularTeamMember} は、ほかのメソッドと違い<b>閲覧者ではなく対象者</b>（カルテの顧客）が
 * チームに在籍する有効な正式メンバーかを判定する。{@link AccessControlService#getTeamMembershipStates} と
 * {@link AccessControlService#isActiveUser} への委譲の AND で、新しい判定器は作らない。</p>
 *
 * <p>{@link #isActiveTeamStaff} も同じく対象者（カルテの担当者）を判定する（CMP-261206-1753）。上の在籍に加え、
 * MEMBER 種別であること（SUPPORTER 種別の在籍が無い）と「チームの ADMIN / DEPUTY_ADMIN、またはチームの MEMBER 向け
 * 権限グループで SERVE_AS_STAFF を持つ」を AND する（CMP-261216-1048）。条件は
 * {@link TeamRecipientAccessQuery#findActiveTeamStaff}（一括判定）の 1 か所に置き、候補一覧
 * {@link #listActiveTeamStaffIds}・一括の {@link #filterActiveTeamStaff} と共有する（CMP-261207-0105）。</p>
 */
@Component
public class ScopeContentAccessGate {

    private static final String TEAM = "TEAM";

    private final AccessControlService accessControlService;
    private final MembersOnlyTeamQuery membersOnlyTeamQuery;
    private final TeamRecipientAccessQuery teamRecipientAccessQuery;
    private final MembershipScopeQueryService membershipScopeQueryService;

    private final OrganizationMembershipService organizationMembershipService;
    private final ParentalConsentService parentalConsentService;
    private final CareLinkService careLinkService;

    @Autowired
    public ScopeContentAccessGate(AccessControlService accessControlService, MembersOnlyTeamQuery membersOnlyTeamQuery,
                                  TeamRecipientAccessQuery teamRecipientAccessQuery,
                                  MembershipScopeQueryService membershipScopeQueryService,
                                  OrganizationMembershipService organizationMembershipService,
                                  ParentalConsentService parentalConsentService, CareLinkService careLinkService) {
        this.accessControlService = accessControlService;
        this.membersOnlyTeamQuery = membersOnlyTeamQuery;
        this.teamRecipientAccessQuery = teamRecipientAccessQuery;
        this.membershipScopeQueryService = membershipScopeQueryService;
        this.organizationMembershipService = organizationMembershipService;
        this.parentalConsentService = parentalConsentService;
        this.careLinkService = careLinkService;
    }

    public ScopeContentAccessGate(AccessControlService accessControlService, MembersOnlyTeamQuery membersOnlyTeamQuery,
                                  TeamRecipientAccessQuery teamRecipientAccessQuery,
                                  MembershipScopeQueryService membershipScopeQueryService) {
        this(accessControlService, membersOnlyTeamQuery, teamRecipientAccessQuery, membershipScopeQueryService,
                null, null, null);
    }

    /** 決済の受益者・後見判定だけを使う構成（単体テスト等）用。 */
    public ScopeContentAccessGate(AccessControlService accessControlService, MembersOnlyTeamQuery membersOnlyTeamQuery,
                                  TeamRecipientAccessQuery teamRecipientAccessQuery,
                                  OrganizationMembershipService organizationMembershipService,
                                  ParentalConsentService parentalConsentService, CareLinkService careLinkService) {
        this(accessControlService, membersOnlyTeamQuery, teamRecipientAccessQuery, null,
                organizationMembershipService, parentalConsentService, careLinkService);
    }

    /** 宛先・所属の一括判定（{@link #filterAccessibleUserIdsInTeam}・{@link #findContentScopesWithoutExemption}）を使わない構成（単体テスト等）用。 */
    public ScopeContentAccessGate(AccessControlService accessControlService, MembersOnlyTeamQuery membersOnlyTeamQuery) {
        this(accessControlService, membersOnlyTeamQuery, null, null);
    }

    /**
     * 中身の読み取りを要求する。違反時は {@link AccessControlService#checkMembership} の非所属拒否と同一の
     * 403（COMMON_002）。
     */
    public void checkScopeContentAccess(Long userId, Long scopeId, String scopeType) {
        if (!canAccessScopeContent(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 正式メンバー以上として中身を読むことを要求する（サポーターに見せない中身の入口）。
     *
     * <p>{@link #canAccessScopeContent} と {@link AccessControlService#isRegularMemberOrAbove} の両方が真であること。
     * 結果を決めるのは後者（在籍を要するので、在籍を失ってロールだけが残った元管理者も通らない）。前者は他の入口と同じ門を
     * 必ず通すための多層防御。
     * SYSTEM_ADMIN を特別扱いしない。違反時は 403（COMMON_002。非所属拒否と同一）。</p>
     */
    public void checkRegularMemberContentAccess(Long userId, Long scopeId, String scopeType) {
        if (!canAccessScopeContent(userId, scopeId, scopeType)
                || !accessControlService.isRegularMemberOrAbove(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 組織配下ツリー（応答母集団）まで含めた読み取りの要求（アンケートの一覧・詳細・集計など、組織発コンテンツの入口用）。
     * 在籍の判定は {@link AccessControlService#checkMembershipOrDescendant(Long, Long, String, boolean)} と同一で、
     * TEAM の非公開チームでは正式メンバー以上であることを AND する（親チーム上限。ORGANIZATION は上限の対象外）。
     * 違反時は 403（COMMON_002。非所属拒否と同一）。
     */
    public void checkScopeContentAccessOrDescendant(Long userId, Long scopeId, String scopeType,
                                                    boolean includeSupporters) {
        accessControlService.checkMembershipOrDescendant(userId, scopeId, scopeType, includeSupporters);
        // 閲覧者本人の読み取り（区分 (a)）: 在籍確認を通過した SYSTEM_ADMIN は上限の対象外（F00 §20.2 規則 6）。
        // SYSTEM_ADMIN の照会は上限に抵触したときだけ。
        if (isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * {@link #checkScopeContentAccess} の真偽版（例外を投げない）。<b>認証済みの閲覧者本人</b>の読み取り用（区分 (a)）:
     * 在籍確認を通過した SYSTEM_ADMIN には親チーム上限を課さない（F00 §20.2 規則 6。本人の既存許可の回復に限る）。
     * 本人以外（宛先・提出者・対象者）の資格判定、シフト、公開トークンの宛先判定には
     * {@link #canAccessScopeContentWithoutExemption} を使う。
     */
    public boolean canAccessScopeContent(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return false;
        }
        if (!accessControlService.isMember(userId, scopeId, scopeType)) {
            return false;
        }
        return !isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType);
    }

    /**
     * 区分 (a) の SYSTEM_ADMIN 免除を効かせるか（CMP-261124-0159 PR-SA・F00 §20.2 規則 6）。閲覧者が SYSTEM_ADMIN で、かつ
     * HTTP の書き込みの要求（POST / PUT / PATCH / DELETE。{@link ReadRequestContext#isWriteRequest}）でないときだけ真。
     * 書き込み・参加・編集の資格へ閲覧用の免除を広げない（呼び出し側が区分を取り違えても書き込みでは免除しない多層防御）。
     * SYSTEM_ADMIN の照会は書き込みでない要求で上限に抵触したときだけ撃つ。
     */
    private boolean exemptsSystemAdmin(Long userId) {
        return userId != null && !ReadRequestContext.isWriteRequest() && accessControlService.isSystemAdmin(userId);
    }

    /**
     * 区分 (b): SYSTEM_ADMIN の免除なしで、在籍し親チーム上限の内側か（CMP-261124-0159 PR-SA）。
     *
     * <p>本人以外（宛先・提出者・対象者・確認者）の資格判定、書き込み・参加・編集の資格（本人であっても）、
     * プラットフォーム権限の短絡を認めない機能（シフト）、未認証のトークン経路の宛先判定に使う。判定は PR-SA 以前の {@link #canAccessScopeContent} と同一。
     * 一括版は {@link #filterAccessibleUserIdsInTeam}。</p>
     */
    public boolean canAccessScopeContentWithoutExemption(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return false;
        }
        if (!accessControlService.isMember(userId, scopeId, scopeType)) {
            return false;
        }
        return !isBeyondTeamContentCap(userId, scopeId, scopeType);
    }

    /**
     * {@link #resolveContentEnrollmentWithoutExemption} の結果。
     *
     * @param withinCap {@link #canAccessScopeContentWithoutExemption} と同じ判定（在籍し、親チーム上限の内側）
     * @param supporter 在籍中の SUPPORTER 種別の行がある（{@code AccessControlService#isSupporter} と同じ判定）
     */
    public record ContentEnrollment(boolean withinCap, boolean supporter) {
    }

    /**
     * 区分 (b) の在籍（{@link #canAccessScopeContentWithoutExemption}）と SUPPORTER であることを、<b>同じ在籍の読み取り</b>から
     * 判定する（CMP-261224-1608 Codex P1）。在籍と SUPPORTER を別々に読むと、その間に commit された加入・付け替え
     * （在籍の無い人の SUPPORTER としての加入など）で 2 つの判定が別の時点の事実になり、資格の無い人を通しうる。
     *
     * <p>在籍中の所属ロール種別を 1 本で読み（{@code AccessControlService#findActiveMembershipRoleKinds}）、親チーム上限は
     * {@link #isBeyondTeamContentCap} と同じ規則（非公開チームでは正式メンバー以上 = MEMBER 種別の在籍、または在籍のある
     * ADMIN / DEPUTY_ADMIN）を、読んだ種別に当てはめて判定する。SYSTEM_ADMIN の免除をしない。</p>
     */
    public ContentEnrollment resolveContentEnrollmentWithoutExemption(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return new ContentEnrollment(false, false);
        }
        Set<String> kinds = accessControlService.findActiveMembershipRoleKinds(userId, scopeId, scopeType);
        if (kinds.isEmpty()) {
            return new ContentEnrollment(false, false);
        }
        boolean supporter = kinds.contains("SUPPORTER");
        if (!TEAM.equals(scopeType)
                || !membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scopeId)).contains(scopeId)) {
            return new ContentEnrollment(true, supporter);
        }
        // 非公開チーム: AccessControlService#isRegularMemberOrAbove と同じ規則を、読んだ在籍の種別に当てはめる。
        boolean regular = kinds.contains("MEMBER") || accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
        return new ContentEnrollment(regular, supporter);
    }

    /**
     * {@link #findContentScopesWithoutExemption} の結果。
     *
     * @param regular   正式メンバー以上の所（{@link #isScopeRegularMemberOrAbove} が真）
     * @param supporter 正式メンバー以上ではないが中身を見られる所（{@link #canAccessScopeContentWithoutExemption} だけが真）
     */
    public record ContentScopes(Set<Long> regular, Set<Long> supporter) {
    }

    /**
     * 利用者が在籍するスコープを、立場ごとに分けて一括で返す（CMP-261230-1946。マイページの集約の検索条件用）。
     *
     * <p>区分 (b)（SYSTEM_ADMIN の免除なし）。各スコープの判定は {@link #isScopeRegularMemberOrAbove} と
     * {@link #canAccessScopeContentWithoutExemption} に一致する。照会は、在籍の 1 本と、MEMBER 種別でない在籍があるときだけ
     * 管理者ロール・利用者の状態・非公開チームの一定本数で、所属数に比例しない。</p>
     */
    public ContentScopes findContentScopesWithoutExemption(Long userId, String scopeType) {
        Set<Long> regular = new LinkedHashSet<>();
        Set<Long> supporter = new LinkedHashSet<>();
        membershipScopeQueryService.findCurrentRoleKindsByScope(userId, ScopeType.valueOf(scopeType)).forEach(
                (scopeId, kinds) -> (kinds.contains("MEMBER") ? regular : supporter).add(scopeId));
        if (!supporter.isEmpty() && accessControlService.isActiveUser(userId)) {
            Set<Long> managed = accessControlService.findAdminOrAboveScopeIds(userId, scopeType);
            supporter.stream().filter(managed::contains).forEach(regular::add);
            supporter.removeAll(managed);
        }
        if (!supporter.isEmpty() && TEAM.equals(scopeType)) {
            supporter.removeAll(membersOnlyTeamQuery.findMembersOnlyTeamIds(supporter));
        }
        return new ContentScopes(regular, supporter);
    }

    /**
     * 複数チームの一括版。読めるチーム ID だけを入力順に返す。
     *
     * <p>在籍資格は既存の {@link AccessControlService#getTeamMembershipStates}（在籍と ADMIN / DEPUTY_ADMIN の
     * 一括取得）で求め、在籍はあるが正式メンバー以上でないチームがあるときだけ、それらに限った非公開チームの判定を
     * 1 本追加する（チーム数・件数に比例しない）。在籍の判定はこの投影の規則（archive 済みの在籍を除く）に従うため、
     * 単体版より狭い側（閲覧不可側）に倒れる。</p>
     */
    public Set<Long> filterAccessibleTeamIds(Long userId, Collection<Long> teamIds) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) {
            return Set.of();
        }
        List<AccessControlService.TeamUserKey> keys = teamIds.stream().filter(Objects::nonNull).distinct()
                .map(teamId -> new AccessControlService.TeamUserKey(teamId, userId)).toList();
        if (keys.isEmpty()) {
            return Set.of();
        }
        Map<AccessControlService.TeamUserKey, AccessControlService.TeamMembershipState> states =
                accessControlService.getTeamMembershipStates(keys);
        List<Long> active = new ArrayList<>();
        List<Long> nonRegular = new ArrayList<>();
        for (AccessControlService.TeamUserKey key : keys) {
            AccessControlService.TeamMembershipState state = states.get(key);
            if (state == null || !state.active()) {
                continue;
            }
            active.add(key.teamId());
            if (!state.regularMemberOrAbove()) {
                nonRegular.add(key.teamId());
            }
        }
        if (nonRegular.isEmpty()) {
            return new LinkedHashSet<>(active);
        }
        Set<Long> capped = membersOnlyTeamQuery.findMembersOnlyTeamIds(nonRegular);
        // 閲覧者本人の一括読み取り（区分 (a)）: 在籍確認を通過する SYSTEM_ADMIN には上限を課さない
        // （F00 §20.2 規則 6。照会は上限に抵触したときだけ 1 本）
        if (capped.isEmpty() || exemptsSystemAdmin(userId)) {
            return new LinkedHashSet<>(active);
        }
        return active.stream().filter(id -> !capped.contains(id))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 1 組織の複数ユーザーのうち、組織に在籍する（{@link #canAccessScopeContentWithoutExemption} が真になる）ユーザー ID を
     * 一括で返す（ユーザー複数版。一覧の候補ごとに問い合わせを増やさないため。照会は人数に依らず 1 本）。
     *
     * <p>本人以外（対象者）の資格判定なので区分 (b)（SYSTEM_ADMIN の免除なし）。ORGANIZATION スコープには親チーム上限が
     * 無いので、単体版の判定は在籍（{@link AccessControlService#isMember}）だけで、その集合版
     * {@link AccessControlService#listActiveMemberIds} と同じ判定源（{@code memberships} の {@code left_at IS NULL}）を使う。</p>
     */
    public Set<Long> filterOrganizationMembersWithoutExemption(Long organizationId, Collection<Long> userIds) {
        if (organizationId == null || userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> members = new java.util.HashSet<>(accessControlService.listActiveMemberIds(organizationId, "ORGANIZATION"));
        return userIds.stream().filter(Objects::nonNull).filter(members::contains)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 1 チームの複数ユーザーのうち、そのチームの中身を読めるユーザー ID を一括で返す（{@link #canAccessScopeContentWithoutExemption}
     * のユーザー複数版。宛先検証などでユーザー数に比例して問い合わせを増やさないため）。
     *
     * <p>本人以外（宛先）の資格判定なので区分 (b)（SYSTEM_ADMIN の免除なし。CMP-261124-0159 PR-SA）。結果は常に
     * {@link #canAccessScopeContentWithoutExemption} と一致する（在籍・正規メンバー行・ACTIVE な管理者ロールの条件を同じにし、
     * 照会は人数・区分の混在に依存せず最大 3 本）。</p>
     */
    public Set<Long> filterAccessibleUserIdsInTeam(Long teamId, Collection<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        // 在籍（left_at IS NULL。単体の isMember と同じ）と、正規メンバー行の有無を 1 照会で取る
        Map<Long, Boolean> members = teamRecipientAccessQuery.findCurrentMembers(teamId, ids);
        if (members.isEmpty()) {
            return Set.of();
        }
        List<Long> nonRegular = members.entrySet().stream().filter(en -> !en.getValue()).map(Map.Entry::getKey).toList();
        boolean capped = !nonRegular.isEmpty()
                && membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(teamId)).contains(teamId);
        // 非公開チームでは、正規メンバー行を持たない在籍者は ACTIVE な ADMIN / DEPUTY_ADMIN ロールを持つときだけ通す
        // （単体の isRegularMemberOrAbove と同じ条件。宛先なので SYSTEM_ADMIN の免除はしない）。ロールと利用者状態は 1 照会で取る。
        Set<Long> admins = capped ? teamRecipientAccessQuery.findActiveExplicitAdmins(teamId, nonRegular) : Set.of();
        Set<Long> result = new LinkedHashSet<>();
        for (Long id : ids) {
            Boolean regular = members.get(id);
            if (regular != null && (!capped || regular || admins.contains(id))) {
                result.add(id);
            }
        }
        return result;
    }

    /**
     * 複数ユーザーのうち、有効な（未削除かつ ACTIVE）アカウントで、スコープの中身を読める人または管理者を一括で返す
     * （CMP-261226-0021。ワークフローの承認者の指定の検証用）。
     *
     * <p>承認判断（{@code WorkflowApprovalService#decide}）の可視判定
     * 「{@link #canAccessScopeContent} または（{@link #isScopeAdminOrAbove} かつ親チーム上限の内側）」のユーザー複数版。
     * 本人以外（承認者として指定された人）の資格判定なので区分 (b)（SYSTEM_ADMIN の免除なし。書き込みの要求では単体側も
     * 免除しない）。退会の受付後・凍結中の利用者は在籍行が残っていても操作できないため除く。照会の本数は人数に依らない。</p>
     */
    public Set<Long> filterActiveContentReadersOrAdmins(Long scopeId, String scopeType, Collection<Long> userIds) {
        if (scopeId == null || userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> active = teamRecipientAccessQuery.findActiveUsers(userIds);
        if (active.isEmpty()) {
            return Set.of();
        }
        boolean team = TEAM.equals(scopeType);
        Set<Long> result = new LinkedHashSet<>(team
                ? filterAccessibleUserIdsInTeam(scopeId, active)
                : filterOrganizationMembersWithoutExemption(scopeId, active));
        List<Long> rest = active.stream().filter(id -> !result.contains(id)).toList();
        if (rest.isEmpty()) {
            return result;
        }
        if (!team) {
            result.addAll(teamRecipientAccessQuery.findActiveExplicitOrganizationAdmins(scopeId, rest));
        } else if (!membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scopeId)).contains(scopeId)) {
            // 非公開チームの管理者は在籍が要り、在籍していれば上の判定で既に通っている（親チーム上限）
            result.addAll(teamRecipientAccessQuery.findActiveExplicitAdmins(scopeId, rest));
        }
        return result;
    }

    /**
     * 1 チームの宛先候補のうち、親チーム上限を越える（非公開チームで正式メンバー以上でない）ユーザー ID を返す
     * （CMP-261124-0159 PR-N・F00 §20.3.1 / §20.5.5 の送出抑止）。
     *
     * <p>本人以外（宛先）の資格判定なので区分 (b)（SYSTEM_ADMIN の免除なし）。公開側のチーム・{@code teamId} が null・
     * 候補が空なら空集合（従来どおり送る）。非公開チームでは {@link #filterAccessibleUserIdsInTeam} に通らない候補
     * （サポーター・ゲスト・在籍の無いロールだけの元管理者・非在籍）を返す。問い合わせは非公開チームの判定 1 本と、
     * 非公開チームのときだけ {@link #filterAccessibleUserIdsInTeam} の最大 3 本（人数に比例しない）。</p>
     *
     * <p>除外する側を返すのは、通知の配送（{@code NotificationDispatchService#dispatchBatch}）が「上限を越える受信者だけを
     * 配送から外す」用途のため（公開側の結果を本戦役前と変えない）。</p>
     */
    public Set<Long> findUserIdsBeyondTeamContentCap(Long teamId, Collection<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty() || !membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(teamId)).contains(teamId)) {
            return Set.of();
        }
        Set<Long> accessible = filterAccessibleUserIdsInTeam(teamId, ids);
        return ids.stream().filter(id -> !accessible.contains(id))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 親チーム上限を越えるか。ただし SYSTEM_ADMIN は上限の対象外（F00 §20.2 規則 6・既存挙動維持）として false。
     * 作成者・結果閲覧者・管理者ロールの成功経路に上限を AND する入口（アンケート結果など）用。
     *
     * <p>区分 (a)（CMP-261124-0159 PR-SA）: <b>認証済みの閲覧者本人</b>が従来の判定（在籍確認・管理者ロール・作成者条件など）を
     * 通過した読み取りにだけ使う。免除は本人の既存許可の回復に限り、本人以外の資格判定・シフト・トークン経路には
     * 免除なしの {@link #isBeyondTeamContentCap}（区分 (b)）を使う。SYSTEM_ADMIN の照会は上限に抵触したときだけ撃つ。</p>
     */
    public boolean isBeyondTeamContentCapUnlessSystemAdmin(Long userId, Long scopeId, String scopeType) {
        return isBeyondTeamContentCap(userId, scopeId, scopeType) && !exemptsSystemAdmin(userId);
    }

    /**
     * 中身を返さない書き込み用の在籍確認。判定は {@link AccessControlService#checkMembership} と同一
     * （呼び出し箇所の意図を明示し、番人で読み取りと区別するための別名。F00 §20.5.1）。
     * 不変条件（非公開チームにサポーター・ゲストが在籍しない）に依拠する。
     */
    public void checkMembershipForWrite(Long userId, Long scopeId, String scopeType) {
        accessControlService.checkMembership(userId, scopeId, scopeType);
    }

    /**
     * 書き込み先として指定された第三者（担当スタッフ等）の在籍確認の真偽版（例外を投げない）。
     * 判定は {@link AccessControlService#isMember} と同一で、親チーム上限は掛けない（閲覧者の認可ではなく
     * 入力値の検証のため。{@link #checkMembershipForWrite} と同じ位置づけで、拒否を呼び出し側が自前のエラーに
     * 変換できるよう例外を投げない。F00 §20.5.1）。
     */
    public boolean isMemberForWrite(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return false;
        }
        return accessControlService.isMember(userId, scopeId, scopeType);
    }

    /** 受益者に適用するスコープ所属を照会する。権限判定と配下組織の応援者条件は既存の定義に従う。 */
    public boolean isBeneficiaryMemberForWrite(Long userId, Long scopeId, String scopeType, boolean memberOnly) {
        if (!memberOnly) {
            return accessControlService.isMemberOrDescendant(userId, scopeId, scopeType, false);
        }
        return accessControlService.hasRoleOrAbove(userId, scopeId, scopeType, "MEMBER")
                || ("ORGANIZATION".equals(scopeType)
                    && organizationMembershipService.isInOrgDistributionAudience(scopeId, userId, false));
    }

    /**
     * 払い手が受益者の承認済み保護者または有効な見守り PARENT かを現在の状態で照会する。
     * 本人払いの判定は呼び出し側が行う。
     */
    public boolean isApprovedPaymentGuardian(Long guardianUserId, Long beneficiaryUserId) {
        if (guardianUserId == null || beneficiaryUserId == null || guardianUserId.equals(beneficiaryUserId)) {
            return false;
        }
        return parentalConsentService.isApprovedGuardian(guardianUserId, beneficiaryUserId)
                || careLinkService.isActiveParentWatcher(guardianUserId, beneficiaryUserId);
    }

    /**
     * 決済などの書き込み操作に対する当該スコープの管理権限を照会する。
     * 既存の管理権限判定を使用し、コンテンツの閲覧範囲は適用しない。
     */
    public void checkAdminOrAboveForWrite(Long userId, Long scopeId, String scopeType) {
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType);
    }

    /** 書込み向けの指定権限照会。既存の TEAM 判定と例外を変更せず委譲する。 */
    public void checkPermissionForWrite(Long userId, Long scopeId, String scopeType, String permissionName) {
        accessControlService.checkPermission(userId, scopeId, scopeType, permissionName);
    }

    /** 書込み向けの組織管理権限照会。既存の ORG 判定と例外を変更せず委譲する。 */
    public void checkAdminOrHasPermissionForWrite(Long userId, Long scopeId, String scopeType, String permissionName) {
        accessControlService.checkAdminOrHasPermission(userId, scopeId, scopeType, permissionName);
    }

    /** 決済などの書き込みに用いる、同じ管理権限照会の真偽版。 */
    public boolean isAdminOrAboveForWrite(Long userId, Long scopeId, String scopeType) {
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープの ADMIN / DEPUTY_ADMIN か（{@link AccessControlService#isAdminOrAbove} への委譲。判定は同一）。
     * 下書きを見せる管理権限の照会用（CMP-261126-2258）。
     */
    public boolean isScopeAdminOrAbove(Long userId, Long scopeId, String scopeType) {
        // CMP-261124-0159 PR-SA: 非公開チームでは在籍の無いロール（user_roles だけの元管理者）を管理者扱いしない
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                && !isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープの正式な会員以上か（{@link AccessControlService#isRegularMemberOrAbove} への委譲。判定は同一）。
     * 在籍だけで通すサポーターを除き、本人の持ち物（自室・自分の掲示など）を会員にだけ見せる読み取りで使う
     * （CMP-261226-0545）。SYSTEM_ADMIN を特別扱いしない。
     */
    public boolean isScopeRegularMemberOrAbove(Long userId, Long scopeId, String scopeType) {
        return accessControlService.isRegularMemberOrAbove(userId, scopeId, scopeType);
    }

    /**
     * {@link #isScopeAdminOrAbove} の区分 (b)（SYSTEM_ADMIN の免除なし。CMP-261224-2206）。管理操作の管理者判定用。
     *
     * <p>当該スコープの ADMIN / DEPUTY_ADMIN（{@link AccessControlService#isAdminOrAbove}）で、かつ TEAM の非公開チームでは
     * 親チーム上限の内側（在籍が要る。{@link #isBeyondTeamContentCap}）であるとき真。在籍を失って {@code user_roles} の
     * ロールだけが残った非公開チームの元管理者は、SYSTEM_ADMIN を兼ねていても、要求の種類（GET を含む）によらず偽
     * （F00 §20.2 規則 9・2026-12-24 マスター裁定 2206 Q3）。公開側のチーム・TEAM 以外のスコープでは
     * {@code isAdminOrAbove} と同一（在籍行を持たない管理者の既存契約を変えない）。</p>
     *
     * <p>使う所: 中身の書き込み・管理操作（ファイル共有のファイルの作成・更新・移動・版の追加・削除、フォルダの更新・削除、
     * 公開リンクの一覧・作成・削除）、ダイジェストの ID 指定操作の所属外判定（CMP-261226-0124）、ダイジェストの手動生成と自動生成設定の作成・更新・削除
     * （CMP-261229-0332）。閲覧者本人の読み取りで既存の SYSTEM_ADMIN の許可を回復する所は
     * {@link #isScopeAdminOrAbove}（区分 (a)）を使う。</p>
     */
    public boolean isScopeAdminOrAboveWithoutExemption(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return false;
        }
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                && !isBeyondTeamContentCap(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープの ADMIN か（プラットフォーム権限だけでは許可しない）。TEAM の非公開チームでは在籍も要る
     * （CMP-261124-0159 PR-SA。在籍を失ってロールだけ残った元管理者を管理者扱いしない）。
     */
    public boolean isScopeAdmin(Long userId, Long scopeId, String scopeType) {
        return accessControlService.isAdmin(userId, scopeId, scopeType)
                && !isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType);
    }

    /**
     * ADMIN、または指定 permission を持つ DEPUTY_ADMIN か
     * （{@link AccessControlService#hasAdminOrPermissionInScope} への委譲。判定は同一）。
     * 下書きを見せる管理権限の照会用（CMP-261126-2258）。
     */
    public boolean hasScopeAdminOrPermission(Long userId, Long scopeId, String scopeType, String permissionName) {
        // CMP-261124-0159 PR-SA: 非公開チームでは在籍の無いロールを管理者扱いしない
        return accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType, permissionName)
                && !isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType);
    }

    /**
     * ADMIN、または指定 permission を権限グループで委任された DEPUTY_ADMIN か
     * （{@link AccessControlService#hasAdminOrDelegatedPermissionInScope} への委譲。CMP-261224-1218）。
     * {@link #hasScopeAdminOrPermission} と違い、DEPUTY_ADMIN の既定付与を数えない。親チーム上限は
     * SYSTEM_ADMIN を免除しない {@link #isBeyondTeamContentCap} で AND する（書き込みの資格判定。免除付きの判定も
     * 書き込みの要求では免除しないので、挙動は同じ。docs/security/03 §3.6）。
     */
    public boolean hasScopeAdminOrDelegatedPermission(Long userId, Long scopeId, String scopeType,
                                                      String permissionName) {
        return accessControlService.hasAdminOrDelegatedPermissionInScope(userId, scopeId, scopeType, permissionName)
                && !isBeyondTeamContentCap(userId, scopeId, scopeType);
    }

    /**
     * ADMIN、または指定 permission を<b>有効権限として持つ</b>か（{@link AccessControlService#isAdmin} と
     * {@link AccessControlService#hasPermission} への委譲。判定は同一）。TEAM の非公開チームでは親チーム上限を AND する。
     *
     * <p>{@link #hasScopeAdminOrPermission} との違い: あちらの DEPUTY_ADMIN 経路は {@code role_permissions.is_default = 1}
     * の既定権限も数えるため、本番 seed で DEPUTY_ADMIN に既定で付く権限（例: {@code MANAGE_CONTENT}）は権限グループの
     * 付与が無くても通る。こちらは {@code RoleService#resolveEffectivePermissions} の解決どおりで、DEPUTY_ADMIN は
     * <b>権限グループで明示的に付与された権限だけ</b>を持つ（F01.2）。掲示板のスレッド・返信の削除
     * （{@code BulletinAccessGuard#requireManageContent}）と同じ判定を、{@code @Transactional} な入口から role の
     * Repository へ越境せずに行うための照会（CMP-261216-0925・マスター裁定 D4）。</p>
     *
     * <p>親チーム上限は SYSTEM_ADMIN を免除しない {@link #isBeyondTeamContentCap}（区分 (b)）で AND する。</p>
     */
    public boolean hasScopeAdminOrEffectivePermission(Long userId, Long scopeId, String scopeType,
                                                      String permissionName) {
        if (userId == null || scopeId == null) {
            return false;
        }
        boolean granted = accessControlService.isAdmin(userId, scopeId, scopeType)
                || accessControlService.hasPermission(userId, scopeId, scopeType, permissionName);
        // CMP-261124-0159 PR-SA: 非公開チームでは在籍の無いロールを管理者扱いしない。新しい経路で、しかも書き込み（削除）の
        // 資格判定なので、SYSTEM_ADMIN を免除しない区分 (b) の上限を使う（docs/security/03 §3.6。免除付きの
        // isBeyondTeamContentCapUnlessSystemAdmin も書き込みの要求では免除しないので、挙動は同じ）
        return granted && !isBeyondTeamContentCap(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープに在籍し（{@link #canAccessScopeContent}）、指定 permission を<b>有効権限として持つ</b>か
     * （{@link AccessControlService#hasPermission} への委譲。ADMIN であることは権限の代わりにしない）。
     * {@code @Transactional} な読み取り入口から、role の Repository へ越境せずに表示の可否を照会するための経路
     * （CMP-261224-1312）。
     */
    public boolean hasScopeEffectivePermission(Long userId, Long scopeId, String scopeType, String permissionName) {
        return canAccessScopeContent(userId, scopeId, scopeType)
                && accessControlService.hasPermission(userId, scopeId, scopeType, permissionName);
    }

    /**
     * 候補スコープのうち、閲覧者が ADMIN、または指定 permission を持つ DEPUTY_ADMIN で、かつ親チーム上限の内側にあるものを
     * 入力順で返す（{@link #hasScopeAdminOrPermission} の横断版。CMP-261124-0159 PR-SA）。
     *
     * <p>管理系ロールのスコープを一括で 1 回引いて候補を絞り、残った候補だけ permission を確認する（従来の横断判定と同じ）。
     * 親チーム上限は {@link #findTeamIdsBeyondContentCap} で<b>まとめて 1 回</b>判定する（候補チーム数に比例して公開範囲の
     * 照会を増やさない）。閲覧者本人の読み取り用（区分 (a)）。</p>
     */
    public Set<Long> filterScopeAdminOrPermissionScopeIds(Long userId, String scopeType, Collection<Long> candidateScopeIds,
                                                          String permissionName) {
        if (userId == null || scopeType == null || candidateScopeIds == null || candidateScopeIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> adminOrAbove = accessControlService.findAdminOrAboveScopeIds(userId, scopeType);
        Set<Long> result = new LinkedHashSet<>();
        for (Long scopeId : candidateScopeIds) {
            if (scopeId != null && adminOrAbove.contains(scopeId) && !result.contains(scopeId)
                    && accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType, permissionName)) {
                result.add(scopeId);
            }
        }
        if (TEAM.equals(scopeType) && !result.isEmpty()) {
            result.removeAll(findTeamIdsBeyondContentCap(userId, result));
        }
        return result;
    }

    /**
     * SYSTEM_ADMIN か（{@link AccessControlService#isSystemAdmin} への委譲。判定は同一。CMP-261124-0159 PR-D4）。
     *
     * <p>門は在籍確認を通過した SYSTEM_ADMIN に上限を課さない（{@link #isBeyondTeamContentCap}。PR-SA で一元化）。本メソッドは、本戦役前に SYSTEM_ADMIN へ許可していた経路
     * （試合詳細と統計。チャットの閲覧は CMP-261227-2127 で撤去）で既存の結果を変えないため（F00 §20.2 規則 6・AC-0159-07）の照会であり、
     * 読み取りの {@code @Transactional} 入口から role の Repository へ推移的に届かせないよう本部品を経由する（D-3T の境界）。</p>
     */
    public boolean isSystemAdmin(Long userId) {
        return userId != null && accessControlService.isSystemAdmin(userId);
    }

    /**
     * 当該スコープに SUPPORTER として在籍するか（{@link AccessControlService#isSupporter} への委譲。判定は同一）。
     * サポーターを対象外とする書き込み（インシデントの状態変更）の資格判定用。{@code @Transactional} 入口から
     * membership の Repository へ推移的に届かせないよう本部品を経由する（D-3T の境界）。
     */
    public boolean isScopeSupporter(Long userId, Long scopeId, String scopeType) {
        return accessControlService.isSupporter(userId, scopeId, scopeType);
    }

    /**
     * 閲覧者が ADMIN / DEPUTY_ADMIN を持つスコープ ID の集合
     * （{@link AccessControlService#findAdminOrAboveScopeIds} への委譲。判定は同一）。
     * 複数スコープの横断で下書きを見せる管理権限を一括で絞り込む照会用（CMP-261126-2258）。
     */
    public Set<Long> findScopeAdminOrAboveScopeIds(Long userId, String scopeType) {
        return accessControlService.findAdminOrAboveScopeIds(userId, scopeType);
    }

    /**
     * 中身を返す管理者専用の読み取り用。ADMIN / DEPUTY_ADMIN であること（{@link AccessControlService#isAdminOrAbove}。拒否は
     * {@link AccessControlService#checkAdminOrAbove} と同一の 403 COMMON_002）に加え、TEAM の非公開チームでは親チーム上限を越えないこと。
     * 判定は {@link #isScopeAdminOrAbove} の 1 回（管理者の照会を二重に撃たない）。
     *
     * <p>{@code checkAdminOrAbove} は {@code user_roles} だけを見て在籍（memberships）を見ないため、在籍を失って
     * ロールだけが残った元管理者がそのまま通る。非公開チームの中身はその経路にも上限を AND する
     * （CMP-261124-0159・F00 §20.4・AC-0159-94）。公開側のチーム・TEAM 以外のスコープでは
     * {@code checkAdminOrAbove} と同一（挙動不変。SYSTEM_ADMIN を特別扱いしない点も同じ）。拒否は同じ 403（COMMON_002）。</p>
     *
     * <p>区分 (a)（CMP-261124-0159 PR-Z。F00 §20.2 規則 6）: 閲覧者本人の読み取りなので、{@code checkAdminOrAbove} を通過した
     * SYSTEM_ADMIN（管理者ロールを兼ねる人）には上限を課さない（本戦役前の許可を変えない）。{@link #isScopeAdminOrAbove} と同じ規則。
     * 書き込みの要求では免除しない（{@link #isBeyondTeamContentCapUnlessSystemAdmin}）。SYSTEM_ADMIN でない、在籍を失ってロールだけが
     * 残った元管理者は従来どおり部外者と同一の 403。</p>
     */
    public void checkScopeAdminOrAboveContentAccess(Long userId, Long scopeId, String scopeType) {
        // 管理者の判定は承認済みの (a) 区分 isScopeAdminOrAbove の 1 回だけ（isAdminOrAbove＋上限。免除の呼び出しを新しい場所に増やさない。
        // SysAdminBypassGuardTest の基準線）。拒否は checkAdminOrAbove と同じ 403 COMMON_002
        if (!isScopeAdminOrAbove(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 複数チームのうち、閲覧者が親チーム上限を越えるチーム ID（{@link #isBeyondTeamContentCap} の一括版。CMP-261124-0159 PR-D4）。
     *
     * <p>非公開チーム（{@code MEMBERS_AND_ABOVE}）で、閲覧者がそのチームの正式メンバー以上（在籍が MEMBER、または在籍したうえで
     * ADMIN / DEPUTY_ADMIN）でないものだけを返す。公開側のチーム・非公開チームの正式メンバー以上は含めない。
     * {@link #filterAccessibleTeamIds} と異なり在籍の有無で絞らないため、ダッシュボードやチャンネル一覧のように
     * 「所属・参加の母集団から上限を越えるものだけを除く」用途に使う（公開側のチームの結果を本戦役前と変えない）。</p>
     *
     * <p>問い合わせは非公開チームの判定 1 本と、非公開チームがあるときだけ在籍資格の一括取得（既存
     * {@link AccessControlService#getTeamMembershipStates} の 2 本）。チーム数・件数に比例しない。在籍資格の投影は archive 済みの
     * 在籍を除くため、単体版より上限を越える側（閲覧不可側）に倒れる。</p>
     */
    public Set<Long> findTeamIdsBeyondContentCap(Long userId, Collection<Long> teamIds) {
        Set<Long> beyond = computeTeamIdsBeyondContentCap(userId, teamIds);
        // 閲覧者本人の一括読み取り（区分 (a)）: SYSTEM_ADMIN は上限の対象外
        // （F00 §20.2 規則 6・CMP-261124-0159 PR-SA。照会は上限越えがあるときだけ 1 本）
        if (!beyond.isEmpty() && exemptsSystemAdmin(userId)) {
            return Set.of();
        }
        return beyond;
    }

    /**
     * {@link #findTeamIdsBeyondContentCap} の区分 (b)（SYSTEM_ADMIN の免除なし。CMP-261124-0159 PR-SA）。
     *
     * <p>母集団が現在の在籍を保証しない一括判定（担当行・参加行など、チームを離脱しても残る行から集めたチーム）に使う。
     * 例: 個人ダッシュボードの「自分の TODO」（担当行は在籍を保証しない。SYSTEM_ADMIN でも離脱したチームの TODO を出さない）。</p>
     */
    public Set<Long> findTeamIdsBeyondContentCapWithoutExemption(Long userId, Collection<Long> teamIds) {
        return computeTeamIdsBeyondContentCap(userId, teamIds);
    }

    /**
     * 中身を返す読み取り相当の POST（例: 提出済みフォームの PDF 生成）用の区分 (a)（CMP-261124-0159 PR-SA）。
     *
     * <p>{@link #isBeyondTeamContentCapUnlessSystemAdmin} は HTTP の書き込みの要求では免除しないが、要求のメソッドだけが
     * POST で、実体は既存の認可（提出者本人・作成者・管理者など）を通過した閲覧者本人の読み取りである経路は、呼び出し側が
     * 区分を明示して本メソッドを使う（要求のメソッドの判定に頼らない）。呼び出し側の既存の認可は免除しないため、書き込み権限は
     * 広がらない。</p>
     */
    public boolean isBeyondTeamContentCapUnlessSystemAdminForContentRead(Long userId, Long scopeId, String scopeType) {
        return isBeyondTeamContentCap(userId, scopeId, scopeType)
                && (userId == null || !accessControlService.isSystemAdmin(userId));
    }

    private Set<Long> computeTeamIdsBeyondContentCap(Long userId, Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) {
            return Set.of();
        }
        List<Long> distinct = teamIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return Set.of();
        }
        Set<Long> membersOnly = membersOnlyTeamQuery.findMembersOnlyTeamIds(distinct);
        if (membersOnly.isEmpty()) {
            return Set.of();
        }
        if (userId == null) {
            return new LinkedHashSet<>(membersOnly);
        }
        List<AccessControlService.TeamUserKey> keys = membersOnly.stream()
                .map(teamId -> new AccessControlService.TeamUserKey(teamId, userId)).toList();
        Map<AccessControlService.TeamUserKey, AccessControlService.TeamMembershipState> states =
                accessControlService.getTeamMembershipStates(keys);
        Set<Long> beyond = new LinkedHashSet<>();
        for (AccessControlService.TeamUserKey key : keys) {
            AccessControlService.TeamMembershipState state = states.get(key);
            if (state == null || !state.active() || !state.regularMemberOrAbove()) {
                beyond.add(key.teamId());
            }
        }
        return beyond;
    }

    /**
     * 利用者がチームに<b>在籍する有効な正式メンバー</b>か（CMP-261205-2114。カルテの顧客の検証用）。
     *
     * <p>次の両方を満たすとき true。どちらも {@link AccessControlService} の既存の照会への委譲で、新しい判定器は作らない。</p>
     * <ul>
     *   <li>{@link AccessControlService#getTeamMembershipStates}: 在籍中（{@code left_at IS NULL} かつ
     *       {@code archived_at IS NULL}）で、{@code role_kind = MEMBER} または明示の ADMIN / DEPUTY_ADMIN。
     *       SUPPORTER・GUEST（在籍なし）・非所属・脱退済み・在籍のアーカイブを除く。</li>
     *   <li>{@link AccessControlService#isActiveUser}: 本人が未削除かつ ACTIVE。退会の受付は在籍を閉じないため、
     *       退会猶予中（{@code users.deleted_at}）・凍結・アーカイブ済みはここで除く。</li>
     * </ul>
     *
     * <p>利用者 ID・チーム ID が null（匿名化済みのカルテの顧客など）なら照会せずに false。
     * SYSTEM_ADMIN を特別扱いしない。トランザクションを開かない（D-3T の境界）。</p>
     */
    public boolean isActiveRegularTeamMember(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return false;
        }
        AccessControlService.TeamUserKey key = new AccessControlService.TeamUserKey(teamId, userId);
        AccessControlService.TeamMembershipState state =
                accessControlService.getTeamMembershipStates(List.of(key)).get(key);
        if (state == null || !state.active() || !state.regularMemberOrAbove()) {
            return false;
        }
        return accessControlService.isActiveUser(userId);
    }

    /**
     * 利用者がチームの<b>担当者になれる在籍中の有効な利用者</b>か（CMP-261206-1753。カルテ・施術記録の担当者の検証用）。
     *
     * <p>次のすべてを満たすとき true。条件は {@link TeamRecipientAccessQuery#findActiveTeamStaff}（一括判定）の 1 か所にあり、
     * 本メソッドはそこへ 1 件で委譲する（候補一覧 {@link #listActiveTeamStaffIds} と定義を共有する。CMP-261207-0105）。</p>
     * <ul>
     *   <li>在籍中（{@code left_at IS NULL} かつ {@code archived_at IS NULL}）の行がある。</li>
     *   <li>在籍中の SUPPORTER 種別の行が無い（在籍が MEMBER 種別）。SUPPORTER 種別で明示の ADMIN / DEPUTY_ADMIN ロールを
     *       持つ人も除く（マスター裁可 (f)。顧客の判定 {@link #isActiveRegularTeamMember} とは意図的に異なる）。</li>
     *   <li>本人が未削除かつ ACTIVE（退会猶予中・凍結・アーカイブ済みを除く）。</li>
     *   <li>チームの ADMIN / DEPUTY_ADMIN（{@code user_roles}）。DEPUTY_ADMIN の permission（MANAGE_CHARTS 等）は問わない
     *       （裁可 (a)）。組織だけの ADMIN はチームのロールでないので除く。<b>または</b>、削除されていないチームの MEMBER 向け
     *       権限グループで担当スタッフの権限（SERVE_AS_STAFF）を持つ（CMP-261216-1048。組織の権限グループは数えない）。</li>
     * </ul>
     *
     * <p>利用者 ID・チーム ID が null なら照会せずに false。SYSTEM_ADMIN を特別扱いしない。
     * トランザクションを開かない（D-3T の境界）。</p>
     */
    public boolean isActiveTeamStaff(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return false;
        }
        // 条件は一括判定の 1 か所に置く（CMP-261207-0105。候補一覧 listActiveTeamStaffIds と定義がずれないように）
        return teamRecipientAccessQuery.findActiveTeamStaff(teamId, List.of(userId)).contains(userId);
    }

    /**
     * 利用者 ID のうち、チームで {@link #isActiveTeamStaff} が真になる人の集合（CMP-261216-1048。施術記録の一括作成の担当者検証用）。
     *
     * <p>{@link TeamRecipientAccessQuery#findActiveTeamStaff}（一括判定。native クエリ 1 本）へ 1 回で委譲し、
     * {@link #isActiveTeamStaff} と定義を共有する（件数に依らず照会は一定で、N+1 にしない）。null の利用者 ID は無視する。</p>
     *
     * @param teamId  チーム ID（null なら照会せず空）
     * @param userIds 判定する利用者 ID（null・空なら照会せず空）
     * @return 担当者になれる利用者 ID
     */
    public Set<Long> filterActiveTeamStaff(Long teamId, Collection<Long> userIds) {
        if (teamId == null || userIds == null) {
            return Set.of();
        }
        List<Long> ids = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Set.of();
        }
        return teamRecipientAccessQuery.findActiveTeamStaff(teamId, ids);
    }

    /**
     * チームで {@link #isActiveTeamStaff} が真になる利用者 ID の一覧（昇順。CMP-261207-0105。カルテの担当者候補）。
     *
     * <p>在籍者（{@link AccessControlService#listActiveMemberIds}。{@code left_at IS NULL}。担当者の在籍条件より緩い母集団）を
     * {@link TeamRecipientAccessQuery#findActiveTeamStaff} で一括判定する。{@link #isActiveTeamStaff} も同じ一括判定を
     * 使うので結果は完全一致し、照会の回数は候補者数に依らず一定（N+1 にしない）。</p>
     *
     * @param teamId チーム ID（null なら空）
     * @return 担当者になれる利用者 ID（昇順）
     */
    public List<Long> listActiveTeamStaffIds(Long teamId) {
        if (teamId == null) {
            return List.of();
        }
        List<Long> members = accessControlService.listActiveMemberIds(teamId, TEAM);
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        return teamRecipientAccessQuery.findActiveTeamStaff(teamId, members).stream().sorted().toList();
    }

    /**
     * 指定した利用者のうち、チームに MEMBER 種別で在籍する有効な人（CMP-261216-1048。通知の宛先の在籍確認用）。
     *
     * <p>条件は {@link #filterActiveTeamStaff} からロール・権限の腕を除いたもの（在籍中・在籍のアーカイブなし・SUPPORTER 行なし・
     * 未削除かつ ACTIVE）。{@link TeamRecipientAccessQuery#findActiveMemberKindMembers} へ 1 回で委譲する。
     * チーム ID が null・利用者が空なら照会せずに空集合。トランザクションを開かない。</p>
     */
    public Set<Long> filterActiveMemberKindMembers(Long teamId, Collection<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        return teamRecipientAccessQuery.findActiveMemberKindMembers(teamId, userIds);
    }

    /**
     * {@link #filterActiveMemberKindMembers} の組織版（CMP-261217-1436。募集管理の門の在籍確認をチームと同じ基準に揃える）。
     * 在籍条件は同じ（在籍中・在籍のアーカイブなし・SUPPORTER 行なし・未削除かつ ACTIVE）。
     * {@link TeamRecipientAccessQuery#findActiveMemberKindOrganizationMembers} へ 1 回で委譲する。
     * 組織 ID が null・利用者が空なら照会せずに空集合。トランザクションを開かない。
     */
    public Set<Long> filterActiveMemberKindOrganizationMembers(Long organizationId, Collection<Long> userIds) {
        if (organizationId == null || userIds == null || userIds.isEmpty()) {
            return Set.of();
        }
        return teamRecipientAccessQuery.findActiveMemberKindOrganizationMembers(organizationId, userIds);
    }

    /**
     * 利用者がスコープ（TEAM / ORGANIZATION）の<b>有効な正式メンバー</b>か（CMP-261225-2346。インシデントの担当者の検証用）。
     *
     * <p>{@link #canAccessScopeContentWithoutExemption} が真で、SUPPORTER の在籍が無く、本人が未削除かつ ACTIVE の人。
     * 条件は {@link TeamRecipientAccessQuery#findActiveRegularMemberIds} の 1 か所にあり、候補一覧
     * {@link #listActiveRegularMemberIds} と共有する。ID が null なら照会せずに false。トランザクションを開かない。</p>
     */
    public boolean isActiveRegularMember(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return false;
        }
        return !teamRecipientAccessQuery.findActiveRegularMemberIds(scopeType, scopeId, userId).isEmpty();
    }

    /** {@link #isActiveRegularMember} が真になる利用者 ID の一覧（昇順。照会は 1 本）。 */
    public List<Long> listActiveRegularMemberIds(Long scopeId, String scopeType) {
        if (scopeId == null) {
            return List.of();
        }
        return teamRecipientAccessQuery.findActiveRegularMemberIds(scopeType, scopeId, null);
    }

    /**
     * {@link #filterActiveMemberKindMembers} の向きを変えたもの: 指定したチーム群のうち、利用者が MEMBER 種別で在籍する有効なチーム
     * （CMP-261225-0240。在籍条件は同じ）。{@link TeamRecipientAccessQuery#findActiveMemberKindTeams} へ 1 回で委譲する。
     * 利用者が null・チームが空なら照会せずに空集合。トランザクションを開かない。
     */
    public Set<Long> filterTeamsWithActiveMemberKindMembership(Long userId, Collection<Long> teamIds) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) {
            return Set.of();
        }
        return teamRecipientAccessQuery.findActiveMemberKindTeams(userId, teamIds);
    }

    /**
     * チームの管理者宛の通知の宛先: 在籍中の ADMIN と、指定した権限を持つ在籍中の DEPUTY_ADMIN を、
     * {@link #filterActiveMemberKindMembers} の在籍条件（MEMBER 種別・在籍のアーカイブなし・SUPPORTER 行なし・
     * 未削除かつ ACTIVE）で絞ったもの（CMP-261216-1048 PR-3。両ロールで条件を揃える）。
     *
     * <p>候補は {@link AccessControlService#listTeamAdminAndPermittedDeputyIds} の 2 本、絞り込みは 1 本で、宛先の人数に依らない。
     * 候補の順を保ち、重複を除く。チーム ID が null なら照会せずに空。トランザクションを開かない。
     * {@code sourceId=null} の通知は可視性の検査が働かないので、この選定がすべてになる。</p>
     */
    public List<Long> listActiveTeamAdminRecipients(Long teamId, String permissionName) {
        if (teamId == null) {
            return List.of();
        }
        List<Long> candidates = accessControlService.listTeamAdminAndPermittedDeputyIds(teamId, permissionName);
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        Set<Long> active = filterActiveMemberKindMembers(teamId, candidates);
        return candidates.stream().filter(active::contains).distinct().toList();
    }

    /**
     * 親チーム上限を越えるか（TEAM の非公開チームで、正式メンバー以上でない）。在籍の有無は問わない
     * （所有者・個別許可の成功経路に上限を AND するための判定。F00 §20.4・AC-0159-94）。
     * TEAM 以外・公開側のチームでは false（teams の主キーの問い合わせ 1 本だけ）。
     *
     * <p>区分 (b)（CMP-261124-0159 PR-SA）: SYSTEM_ADMIN の免除をしない。正式メンバー以上は在籍（memberships）を要し、
     * 在籍を失って {@code user_roles} の ADMIN / DEPUTY_ADMIN だけが残った元管理者は上限を越える
     * （{@link AccessControlService#isRegularMemberOrAbove}）。本人以外（宛先・提出者・対象者）の資格判定、シフト、公開トークンの
     * 宛先判定、所有者・個別許可の成功経路はこちらを使う。認証済みの閲覧者本人の読み取りで従来の判定を通過した SYSTEM_ADMIN の
     * 許可を回復するときだけ {@link #isBeyondTeamContentCapUnlessSystemAdmin}（区分 (a)）を使う。</p>
     */
    public boolean isBeyondTeamContentCap(Long userId, Long scopeId, String scopeType) {
        if (!TEAM.equals(scopeType) || scopeId == null) {
            return false;
        }
        if (!membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scopeId)).contains(scopeId)) {
            return false;
        }
        return userId == null || !accessControlService.isRegularMemberOrAbove(userId, scopeId, scopeType);
    }
}
