package com.mannschaft.app.role.service;

import com.mannschaft.app.role.entity.PermissionEntity;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.RolePermissionEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.entity.TeamRolePermissionEntity;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.auth.service.UserRowLockService.UserState;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.RolePermissionRepository;
import com.mannschaft.app.role.repository.PermissionRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.PermissionGroupPermissionRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.role.repository.TeamRolePermissionRepository;
import com.mannschaft.app.role.RoleErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.dto.ScopeRoleUserContact;
import com.mannschaft.app.role.dto.ScopeUserRoleResponse;
import com.mannschaft.app.role.dto.UserRoleOnlyDiffRow;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.MembershipEndCause;
import com.mannschaft.app.membership.domain.MembershipJoinCause;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.team.event.TeamMemberAuditEvent;
import com.mannschaft.app.organization.event.OrganizationMemberAuditEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * ロール・権限管理の中核サービス。
 * ロール割当・変更・除名・退会・有効権限解決を提供する。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class RoleService {

    private final UserRoleRepository userRoleRepository;
    private final RoleRepository roleRepository;
    private final RolePermissionRepository rolePermissionRepository;
    private final PermissionRepository permissionRepository;
    private final PermissionGroupRepository permissionGroupRepository;
    private final PermissionGroupPermissionRepository permissionGroupPermissionRepository;
    private final UserPermissionGroupRepository userPermissionGroupRepository;
    private final TeamRolePermissionRepository teamRolePermissionRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final MembershipService membershipService;
    private final RolePermissionCleanupService rolePermissionCleanupService;

    private final UserRowLockService userRowLockService;
    private final AdminRoleMutationLockService adminRoleMutationLockService;
    private final PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    private final MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;
    /** 先行リリースの閉鎖（early_release A3-4: 閉鎖中に新しい応援者を作らない。CMP-261212-1852）。 */
    private final ExtendedScopeGate extendedScopeGate;
    /** CMP-261124-0159 PR-N: 非公開チームの宛先の絞り込み（{@link #restrictToTeamContentAudience}）用の公開範囲の照会。 */
    private final com.mannschaft.app.common.MembersOnlyTeamQuery membersOnlyTeamQuery;

    /**
     * 自己プロキシ参照（issue #2544）。{@code @Cacheable} は Spring AOP プロキシ経由でのみ作用するため、
     * {@link #hasPermission} から {@link #resolveEffectivePermissions} を呼ぶ際に
     * {@code this.} で呼ぶとプロキシをバイパスし、認可判定の主経路でキャッシュが一切効かない。
     * 循環参照を避けるため {@link Lazy} を付けたフィールド注入とする。
     */
    @Autowired
    @Lazy
    private RoleService self;

    /** チーム自身の ADMIN / DEPUTY_ADMIN ロールを確認する。上位スコープの権限は継承しない。 */
    public boolean hasExplicitTeamAdminRole(Long userId, Long teamId) {
        return userRoleRepository.countTeamAdminByUserIdAndTeamId(userId, teamId) > 0;
    }

    /** 束1 権限昇格根治: 操作者が持つべき権限ロール（user_roles 由来）。 */
    private static final Set<String> ADMIN_ROLE_NAMES = Set.of("ADMIN", "DEPUTY_ADMIN");

    /**
     * ロール変更（{@link #changeRole}）の変更先として指定できるロール名（F01.2 03「ロール変更フロー」手順 3。
     * CMP-261212-2146）。SYSTEM_ADMIN（スコープを持たないプラットフォームロール）や登録外の並行ロールを
     * スコープ付きの user_roles 行にすると、有効ロールの算出がその名前と priority をそのまま採り、そのスコープで
     * ADMIN 以上になるため、名前の完全一致で許可リストに限る。ADMIN への昇格は別途 ADMIN 限定ガードで絞る。
     */
    private static final Set<String> CHANGE_ROLE_TARGET_NAMES =
            Set.of("ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST");

    /**
     * 指定の時刻に、指定スコープに在籍していた利用者の ID を取得する（履歴の在籍行を含む。今の在籍・利用者の状態は見ない）。
     *
     * <p>ロール変更は在籍行を閉じて新しい行を作るため、今の行の加入時刻だけでは「その時に居たか」を判定できない。
     * 本番の時刻列は秒精度なので、{@code at} と同じ秒に加入した人も在籍していたとみなす。</p>
     */
    public Set<Long> listScopeMemberIdsAt(String scopeType, Long scopeId, LocalDateTime at) {
        LocalDateTime second = at.truncatedTo(ChronoUnit.SECONDS);
        return userRoleRepository.findMemberUserIdsAt(ScopeType.valueOf(scopeType), scopeId,
                second, second.plusSeconds(1));
    }

    /**
     * 指定スコープのロール割当を持つ利用者の ID を取得する。
     *
     * <p>非公開チームでは正式メンバー以上だけ（{@link UserRoleRepository#findUserIdsByScope} の CMP-261124-0159 PR-N の
     * 絞り込み）。フォロワーなど別の母集団と合わせて宛先にするときは、和に {@link #restrictToTeamContentAudience} を掛ける。</p>
     */
    public List<Long> listScopeRoleHolderIds(String scopeType, Long scopeId) {
        return userRoleRepository.findUserIdsByScope(scopeType, scopeId);
    }

    /**
     * チームの中身を知らせる宛先の候補を、非公開チームでは正式メンバー以上だけに絞る
     * （CMP-261124-0159 PR-N・F00 §20.5.4・AC-0159-38）。
     *
     * <p>{@code scopeType} が TEAM でない・公開側のチームなら候補をそのまま返す（重複除去・順序保持。挙動不変）。
     * 非公開チームなら {@link UserRoleRepository#findUserIdsByScope}（共通の門の宛先判定と同じ規則。
     * 区分 (b)）に含まれる候補だけを返す。メンバー・サポーター・フォロワーなど複数の母集団の和に一度に掛けられる。
     * 問い合わせは公開範囲の照会 1 本と、非公開チームのときだけ宛先 1 本（候補の人数に比例しない）。</p>
     *
     * @param scopeType スコープ種別の名前
     * @param scopeId   スコープ ID
     * @param userIds   宛先の候補
     * @return 絞り込み後の宛先
     */
    public List<Long> restrictToTeamContentAudience(String scopeType, Long scopeId, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        List<Long> candidates = userIds.stream().filter(Objects::nonNull).distinct().toList();
        if (!"TEAM".equals(scopeType) || scopeId == null
                || !membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scopeId)).contains(scopeId)) {
            return candidates;
        }
        Set<Long> audience = new HashSet<>(userRoleRepository.findUserIdsByScope("TEAM", scopeId));
        return candidates.stream().filter(audience::contains).toList();
    }

    /**
     * 操作者が当該スコープの ADMIN 本人であることを要求する（{@code AccessControlService#checkScopeAdminOnly} と同じ意味。
     * SYSTEM_ADMIN は兼任でも拒否）。権限グループの割当を持つ対象の除名・ロール変更の判定（CMP-261211-1354）に使う。
     *
     * <p>AccessControlService は RoleService に依存するため、注入すると DI 循環になる。そのため {@code user_roles}＋{@code roles} を
     * 直接引くローカル私設ヘルパーとして持つ。</p>
     *
     * @param deniedCode SYSTEM_ADMIN 以外を拒否するときのエラーコード（割当起因の拒否は ROLE_021）。SYSTEM_ADMIN（兼任を含む）は
     *                   checkScopeAdminOnly と同じ COMMON_002 で拒否する（運用管理専用で、割当の有無が理由ではないため）
     */
    private void requireActorScopeAdminOnly(Long scopeId, String scopeType, Long actorUserId, ErrorCode deniedCode) {
        // checkScopeAdminOnly と同じ意味: SYSTEM_ADMIN（監査 read-only）は兼任でも無条件拒否。
        // AccessControlService#isSystemAdmin と同じ下位層の判定（existsSystemAdminByUserId）を使う。
        boolean systemAdmin = userRoleRepository.existsSystemAdminByUserId(actorUserId) > 0;
        boolean isAdmin = !systemAdmin && userRoleRepository.isActiveUser(actorUserId)
                && findUserRole(actorUserId, scopeId, scopeType)
                .flatMap(ur -> roleRepository.findById(ur.getRoleId()))
                .map(RoleEntity::getName)
                .filter("ADMIN"::equals)
                .isPresent();
        if (!isAdmin) {
            throw new BusinessException(systemAdmin ? CommonErrorCode.COMMON_002 : deniedCode);
        }
    }

    private void requireActorAdmin(Long scopeId, String scopeType, Long actorUserId) {
        boolean isAdmin = userRoleRepository.isActiveUser(actorUserId)
                && findUserRole(actorUserId, scopeId, scopeType)
                .flatMap(ur -> roleRepository.findById(ur.getRoleId()))
                .map(RoleEntity::getName)
                .filter(ADMIN_ROLE_NAMES::contains)
                .isPresent();
        if (!isAdmin) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * ADMIN への昇格は、当該スコープの ADMIN だけに限定する。DEPUTY_ADMIN は 403（COMMON_002）。
     * {@link #requireActorAdmin} を通過した後の追加ゲートとして各 public 入口（assignRole / changeRole）から呼ぶ。
     * ADMIN・別の DEPUTY_ADMIN を降格・除名する操作は、対象を守る別の判定
     * {@link #requireActorMayRevokePrivilegedTarget}（ROLE_022。CMP-261225-1332）で止める。
     */
    private void requireActorIsScopeAdmin(Long scopeId, String scopeType, Long actorUserId) {
        if (!isScopeAdmin(scopeId, scopeType, actorUserId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** 当該スコープの {@code user_roles} が ADMIN か（SYSTEM_ADMIN を見分けない。{@link #requireActorIsScopeAdmin} と同じ意味）。 */
    private boolean isScopeAdmin(Long scopeId, String scopeType, Long userId) {
        return findUserRole(userId, scopeId, scopeType)
                .flatMap(ur -> roleRepository.findById(ur.getRoleId()))
                .map(RoleEntity::getName)
                .filter("ADMIN"::equals)
                .isPresent();
    }

    /**
     * 規則 B（CMP-261225-1332・マスター裁定 2026-12-25）: ADMIN と、自分以外の DEPUTY_ADMIN の除名・降格（ロール変更・
     * 既存ロールの上書き付与）は、当該スコープの ADMIN だけ。DEPUTY_ADMIN は 403 {@code ROLE_022}。チーム・組織共通。
     *
     * <p>対象を守る判定であり、ADMIN への昇格を止める判定（{@link #requireActorIsScopeAdmin}・COMMON_002）とは別の責務。
     * 自分自身の降格・除名は退会と同じ扱いで対象外（最後の管理者の判定は呼び出し元で従来どおり行う）。
     * 対象が割当を持つなら、従来どおり割当起因の {@code ROLE_021} を優先する（CMP-261211-1354 の契約）。
     * 呼び出し元は、操作者の認可（{@link #requireActorAdmin}・部外者は COMMON_002）の後、最後の管理者の判定（ROLE_004）と
     * 副作用の前に呼ぶ（ADMIN の人数を漏らさない）。SYSTEM_ADMIN を見分ける分岐は置かない（兼任者は user_roles のロールで扱う）。</p>
     *
     * @param targetRole 対象の当該スコープの user_roles 行（無ければ対象外。在籍だけのメンバーは ADMIN・DEPUTY_ADMIN ではない）
     */
    private void requireActorMayRevokePrivilegedTarget(Long scopeId, String scopeType, Long targetUserId,
                                                       Optional<UserRoleEntity> targetRole, Long actorUserId) {
        if (targetRole.isEmpty() || targetUserId.equals(actorUserId)) {
            return;
        }
        boolean privilegedTarget = roleRepository.findById(targetRole.get().getRoleId())
                .map(RoleEntity::getName)
                .filter(ADMIN_ROLE_NAMES::contains)
                .isPresent();
        if (!privilegedTarget || isScopeAdmin(scopeId, scopeType, actorUserId)) {
            return;
        }
        // 割当を持つ対象は ROLE_021 を優先する（FE が割当起因の理由を出せるように。判定は読み取りだけ）
        requireActorScopeAdminIfTargetHasAssignments(scopeId, scopeType, targetUserId, actorUserId);
        throw new BusinessException(RoleErrorCode.ROLE_022);
    }

    /**
     * 入口の関所（CMP-261124-0159・F01.2 03「入口の関所」）: TEAM で GUEST / SUPPORTER を付与・変更するときは、
     * user_roles・memberships の行に触れる前にチーム行を {@code FOR SHARE} で読み、非公開チームなら 403 TEAM_073。
     * 操作者の認可（{@code requireActorAdmin} 等）の後に呼ぶ（判定順: 既存の認可 → 公開範囲）。
     */
    private void requireSupporterOrGuestEntryAllowed(Long scopeId, String scopeType, String roleName) {
        if ("TEAM".equals(scopeType) && MembersOnlyTeamEntryGuard.isSupporterOrGuestRole(roleName)) {
            membersOnlyTeamEntryGuard.assertSupporterEntryAllowed(scopeId);
        }
    }

    /**
     * 対象が当該スコープの権限グループの割当を 1 件でも持つなら、操作者にスコープの ADMIN 本人（SYSTEM_ADMIN 不可）を要求する
     * （CMP-261211-1354・マスター裁定 2026-12-15）。降格・昇格（ロール変更・上書き付与）・除名に共通で使い、
     * 割当の権限の中身は問わない（割当は ADMIN だけが付けられるので、DEPUTY_ADMIN がロール操作で ADMIN の委譲を剥がせないようにする）。
     * 割当の除去は不可逆なので、副作用（delete / 割当除去）より前に判定する。
     * AccessControlService は RoleService に依存するため注入できない（循環）。ADMIN 判定は
     * AccessControlService#checkScopeAdminOnly と同じ意味（ADMIN ロールのみ・同じ COMMON_002）を本クラスで行う。
     */
    private void requireActorScopeAdminIfTargetHasAssignments(Long scopeId, String scopeType, Long targetUserId,
                                                              Long actorUserId) {
        if (rolePermissionCleanupService.hasAssignmentsInScope(targetUserId, scopeId, scopeType)) {
            // 割当起因の拒否は ROLE_021（他の権限不足の COMMON_002 と区別し、FE が理由を出せるようにする）
            requireActorScopeAdminOnly(scopeId, scopeType, actorUserId, RoleErrorCode.ROLE_021);
        }
    }

    /**
     * ユーザーにロールを割り当てる。
     */
    @Transactional
    public void assignRole(Long scopeId, String scopeType, Long targetUserId, Long roleId, Long grantedBy) {
        lockUsers(grantedBy, targetUserId);
        // 運営アカウント（SYSTEM_ADMIN）はテナントに所属できない（戦役 Z-A PR2）。
        platformAccountAffiliationPolicy.assertAffiliatable(targetUserId);
        // ロール存在確認
        RoleEntity assignedRole = roleRepository.findById(roleId)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));

        // CMP-052 権限付与経路の防御対称化: 付与先のアカウントが生存している（未削除かつ ACTIVE）ことを確認する。
        // transferOwnership（CMP-050）にのみ入っていた確認を assignRole にも広げる。凍結・退会済みユーザーへ
        // ADMIN を与えるとスコープが恒久的に操作不能（唯一の管理者が操作できない状態）になりうるため。
        // 他人のアカウント状態を漏らさないよう、本メソッド内の他の拒否と同じ ROLE_001 へ畳む。
        // role→auth の Repository 直接依存（D-3/D-5）を避けるため判定は UserRoleRepository 側に置く。
        if (!userRoleRepository.isActiveUser(targetUserId)) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }
        // P2: ロール付与も変更・削除と同じく、当該scopeの管理者だけに限定する。
        requireActorAdmin(scopeId, scopeType, grantedBy);
        // 入口の関所: 非公開チームへの GUEST / SUPPORTER の付与は 403 TEAM_073（CMP-261124-0159）。
        // 判定順は「既存の認可 → 公開範囲」: 現職 ADMIN の上書き（降格）権限を先に確認してから関所を通す。
        // 既存ロールの読み取りはロックを取らず、チーム行のロックはロール行（管理者行）のロックより前に取る。
        Optional<UserRoleEntity> existingRole = findUserRole(targetUserId, scopeId, scopeType);
        boolean existingAdmin = existingRole.map(this::isAdminRole).orElse(false);
        // 規則 B（CMP-261225-1332）: ADMIN・別の DEPUTY_ADMIN の既存ロールの上書きは ADMIN だけ（DEPUTY_ADMIN は ROLE_022）。
        // 新しく付ける場合・在籍だけ（user_roles 行なし）の場合は対象外。
        requireActorMayRevokePrivilegedTarget(scopeId, scopeType, targetUserId, existingRole, grantedBy);
        // 上書き付与はロール変更と同じ（CMP-261211-1354）: 割当を持つ対象のロールを変えるのはスコープの ADMIN だけ。
        // user_roles 行の有無で分けない: 在籍だけ（memberships のみ）のメンバーも実効ロールで割当を受けられ、末尾の
        // removeMismatched が付与後のロールに合わない割当を外すため（Codex 3 回目 1）。
        requireActorScopeAdminIfTargetHasAssignments(scopeId, scopeType, targetUserId, grantedBy);
        requireSupporterOrGuestEntryAllowed(scopeId, scopeType, assignedRole.getName());

        // 既存ロール存在チェック → 上書き
        // 上書き時は changeRole と同様に flush して DELETE を先に確定させる
        // （uq_user_roles_user_scope ユニーク制約の衝突回避。詳細は changeRole 参照）。
        boolean assignedAdmin = "ADMIN".equals(assignedRole.getName());
        if (existingRole.isPresent()) {
            UserRoleEntity existing = existingRole.get();
            if (existingAdmin || assignedAdmin) {
                requireActorIsScopeAdmin(scopeId, scopeType, grantedBy);
                List<Long> lockedAdminUserIds =
                        adminRoleMutationLockService.lockScopeAdminRowsAfterUsersLocked(scopeId, scopeType);
                if (existingAdmin && !assignedAdmin) {
                    checkLastAdmin(existing, lockedAdminUserIds);
                }
            }
            userRoleRepository.delete(existing);
            userRoleRepository.flush();
        } else if (assignedAdmin) {
            requireActorIsScopeAdmin(scopeId, scopeType, grantedBy);
            adminRoleMutationLockService.lockScopeAdminRowsAfterUsersLocked(scopeId, scopeType);
        }

        var builder = UserRoleEntity.builder()
                .userId(targetUserId)
                .roleId(roleId)
                .grantedBy(grantedBy);
        if ("TEAM".equals(scopeType)) {
            builder.teamId(scopeId);
        } else {
            builder.organizationId(scopeId);
        }
        userRoleRepository.save(builder.build());

        log.info("ロール割当完了: scopeType={}, scopeId={}, userId={}, roleId={}, grantedBy={}",
                scopeType, scopeId, targetUserId, roleId, grantedBy);

        // F00.5 認可基盤根治: memberships にも MEMBER として入会させる。
        // 認可（AccessControlService.isMember）は memberships を真実の源とするため、
        // user_roles だけでは割当対象者が当該スコープから 403 で締め出される構造的欠陥を防ぐ。
        // join 自身が MembershipChangedEvent(ASSIGNED) を発火するため、
        // 従来この直後に手動発火していた同イベントは二重発火回避のため削除し join に一本化した。
        boolean alreadyMember = membershipService.isActiveMember(
                targetUserId, ScopeType.valueOf(scopeType), scopeId);
        // 既にロールを持つ人の上書きと、正式メンバーでないロール（GUEST・SUPPORTER）の割当は、新しい参加として扱わない。
        MembershipJoinCause joinCause = existingRole.isEmpty()
                && membershipKindForRole(assignedRole.getName()) == RoleKind.MEMBER
                ? MembershipJoinCause.NEW : MembershipJoinCause.BACKFILL;
        MembershipCreateRequest joinReq = memberJoinRequest(
                targetUserId, scopeId, scopeType, grantedBy, "ROLE_ASSIGN", joinCause);
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(List.of(targetUserId)), () -> membershipService.join(joinReq));
        boolean organizationAdminRevoked = "ORGANIZATION".equals(scopeType) && existingAdmin && !assignedAdmin;
        if (alreadyMember || organizationAdminRevoked) {
            eventPublisher.publishEvent(new MembershipChangedEvent(
                    targetUserId, scopeType, scopeId, MembershipChangedEvent.ChangeType.CHANGED,
                    false, organizationAdminRevoked));
        }
        rolePermissionCleanupService.removeMismatched(targetUserId, scopeId, scopeType, assignedRole.getName());
    }

    /**
     * スコープ内のユーザー（ロール割当）一覧を取得する。
     *
     * <p>認可根治 Wave5: 従来は {@code AdminDashboardController} が {@code UserRoleRepository} を
     * 直叩きし {@code Page<UserRoleEntity>} を生返却していた（Entity をレスポンスに晒さない規約に違反）。
     * ドメイン境界の原則に従い、role ドメインの本メソッドで entity → DTO 変換まで完結させ、
     * admin ドメインが {@code UserRoleEntity} を参照しなくて済むようにする。</p>
     *
     * <p><b>認可は呼び出し元（Controller の public 入口）の責務</b>。
     * {@code AdminDashboardController#getUsers} が
     * {@code accessControlService.checkAdminOrAbove} で scope 認可済みであることを前提とする。</p>
     *
     * @param scopeId   スコープID（チームID または 組織ID）
     * @param scopeType スコープ種別（TEAM/ORGANIZATION）
     * @param pageable  ページネーション情報
     * @return スコープ内のロール割当ページ
     */
    public Page<ScopeUserRoleResponse> getScopeUsers(Long scopeId, String scopeType, Pageable pageable) {
        Page<UserRoleEntity> page = "TEAM".equals(scopeType)
                ? userRoleRepository.findByTeamId(scopeId, pageable)
                : userRoleRepository.findByOrganizationId(scopeId, pageable);
        return page.map(RoleService::toScopeUserRoleResponse);
    }

    /** {@link UserRoleEntity} をスコープ内ユーザー DTO へ変換する。 */
    private static ScopeUserRoleResponse toScopeUserRoleResponse(UserRoleEntity entity) {
        return new ScopeUserRoleResponse(
                entity.getId(),
                entity.getUserId(),
                entity.getRoleId(),
                entity.getTeamId(),
                entity.getOrganizationId(),
                entity.getGrantedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    /**
     * ユーザーのロールを変更する。最後のADMIN保護チェック付き。
     */
    @Transactional
    public void changeRole(Long scopeId, String scopeType, Long targetUserId,
                           RoleChangeRequest req, Long changedBy) {
        lockUsers(changedBy, targetUserId);
        // 運営アカウント（SYSTEM_ADMIN）はテナントに所属できない（戦役 Z-A PR2）。
        platformAccountAffiliationPolicy.assertAffiliatable(targetUserId);
        // 束1 権限昇格根治（Service 層二重防御）: 操作者が当該スコープの ADMIN/DEPUTY_ADMIN であることを要求。
        requireActorAdmin(scopeId, scopeType, changedBy);

        // 新ロール存在確認＋変更先の許可リスト（CMP-261212-2146）。操作者の認可（上の requireActorAdmin）の後、
        // 対象の状態を読む前・副作用の前に判定する。許可リスト外（SYSTEM_ADMIN・登録外ロール）は存在しない roleId と
        // 同じ ROLE_001 に畳む（変更できないロールの存在を教えない）。
        RoleEntity requestedRole = roleRepository.findById(req.getRoleId())
                .filter(role -> role.getName() != null && CHANGE_ROLE_TARGET_NAMES.contains(role.getName()))
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));
        boolean requestedAdmin = "ADMIN".equals(requestedRole.getName());
        if (requestedAdmin) {
            // ADMIN への昇格は当該スコープの ADMIN のみ（DEPUTY_ADMIN は 403）。対象の在籍有無に依らず先に弾く。
            requireActorIsScopeAdmin(scopeId, scopeType, changedBy);
        }
        // 入口の関所: 非公開チームでの GUEST / SUPPORTER への変更（降格・非所属者への付与）は 403 TEAM_073
        // （CMP-261124-0159）。対象のロール行の有無（ROLE_001）より前に判定する。
        // 判定順は「既存の認可 → 公開範囲」: 現職 ADMIN の降格権限（ADMIN のみ）を先に確認してから関所を通す。
        Optional<UserRoleEntity> currentOpt = findUserRole(targetUserId, scopeId, scopeType);
        if ("TEAM".equals(scopeType)) {
            // CMP-261124-0159 PR-RC: ロール変更は在籍の区分（memberships.role_kind）も書き換えうるので、TEAM では常に、
            // ロール行・在籍行に触れる前にチーム行を FOR SHARE で取り、非公開化（チーム行 FOR UPDATE → サポーターの在籍・
            // GUEST の割当を外す）と直列化する（F01.2 03 のロック順: users → teams → user_roles・memberships）。
            membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(scopeId);
            if (currentOpt.isPresent() && roleRepository.findById(currentOpt.get().getRoleId()).map(RoleEntity::getName)
                    .filter(MembersOnlyTeamEntryGuard::isSupporterOrGuestRole).isPresent()) {
                // REPEATABLE READ の外側スナップショットではなく、チーム行の取得後の最新のロール行を読む（ロックつき）。
                // 非公開化が先に GUEST の割当を消してコミットしていれば空になり、下で ROLE_001 になる
                currentOpt = userRoleRepository.findByUserIdAndTeamIdForUpdate(targetUserId, scopeId);
            }
        }
        // 規則 B（CMP-261225-1332）: ADMIN・別の DEPUTY_ADMIN の降格は ADMIN だけ（DEPUTY_ADMIN は ROLE_022。従来の ADMIN の
        // 降格の拒否 COMMON_002 もここへそろえた）。公開範囲の関所（TEAM_073）・閉鎖（FEATURE_GATE_001）より先に判定する。
        requireActorMayRevokePrivilegedTarget(scopeId, scopeType, targetUserId, currentOpt, changedBy);
        // 公開範囲の関所の対象（TEAM の SUPPORTER / GUEST への変更）と閉鎖の対象（SUPPORTER への変更。チーム・組織）に限り、
        // 関所・閉鎖より先に剥奪権限を判定する（操作権限のない利用者へ TEAM_073 で公開範囲を、FEATURE_GATE_001 で閉鎖の状態を
        // 示さない。従来どおり COMMON_002）。それ以外のロール変更は、従来どおり対象の生存確認（ROLE_001）の後に判定する（下記）。
        boolean entryGated = ("TEAM".equals(scopeType)
                && MembersOnlyTeamEntryGuard.isSupporterOrGuestRole(requestedRole.getName()))
                || "SUPPORTER".equals(requestedRole.getName());
        if (entryGated) {
            requireActorScopeAdminIfTargetHasAssignments(scopeId, scopeType, targetUserId, changedBy);
        }
        // CMP-261212-1852（early_release A3-4）: 閉鎖中は SUPPORTER への変更を拒否する（403 FEATURE_GATE_001）。招待の発行・承諾・
        // 申請の承認と同じ判定（InviteRolePolicy#requireOpenFor）。PR-RC（CMP-261124-0159）で changeRole が本物のサポーター在籍を作るようになったため。
        // 判定順: 操作者の認可（上の requireActorAdmin・ADMIN の降格は ADMIN だけ・剥奪権限）→ 閉鎖 → 公開範囲の関所（TEAM_073）。
        // 閉鎖は全体にかかるので、非公開チームでも TEAM_073 より先に返す。対象の在籍の有無（ROLE_001）・副作用より前に置く。
        InviteRolePolicy.requireOpenFor(requestedRole.getName(), extendedScopeGate);
        requireSupporterOrGuestEntryAllowed(scopeId, scopeType, requestedRole.getName());

        // PR-RC: 対象の在籍の区分を最新の行で読む（ロックつき。TEAM はチーム行の取得後）。所属だけのメンバー・サポーター
        // （user_roles 行が無い）も変更の対象にする。ロール行も在籍も無い（当該スコープの範囲外の）利用者は従来どおり ROLE_001。
        ScopeType membershipScope = "TEAM".equals(scopeType) ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        RoleKind currentKind = membershipService.findActiveRoleKindForUpdate(targetUserId, membershipScope, scopeId)
                .orElse(null);
        if (currentOpt.isEmpty() && currentKind == null) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }
        UserRoleEntity current = currentOpt.orElse(null);

        boolean currentAdmin = current != null && isAdminRole(current);
        // 最新のロール行（TEAM はチーム行の取得後に読み直しうる）で規則 B を確かめ直す。最後の管理者の判定より前。
        requireActorMayRevokePrivilegedTarget(scopeId, scopeType, targetUserId, currentOpt, changedBy);
        if (currentAdmin || requestedAdmin) {
            if (requestedAdmin) {
                // ADMIN への昇格は当該スコープの ADMIN のみ（DEPUTY_ADMIN は 403 COMMON_002。冒頭の判定の再確認）。
                requireActorIsScopeAdmin(scopeId, scopeType, changedBy);
            }
            List<Long> lockedAdminUserIds =
                    adminRoleMutationLockService.lockScopeAdminRowsAfterUsersLocked(scopeId, scopeType);
            if (currentAdmin) {
                checkLastAdmin(current, lockedAdminUserIds);
            }
        }

        // CMP-052 権限付与経路の防御対称化: 変更対象のアカウントが生存している（未削除かつ ACTIVE）ことを確認する。
        // 在籍・権限確認をすべて終えた後、副作用（delete / save / イベント発行）より前に置く。
        // 理由・ErrorCode を ROLE_001 に畳む方針・配置場所は assignRole のコメント参照。
        if (!userRoleRepository.isActiveUser(targetUserId)) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }

        if (!entryGated) {
            // CMP-261211-1354（裁定 2026-12-15）: 割当を持つ対象の降格・昇格はスコープの ADMIN だけ（割当の中身を問わない）。
            requireActorScopeAdminIfTargetHasAssignments(scopeId, scopeType, targetUserId, changedBy);
        }

        // 既存を削除して新規作成
        // 根治: delete 直後に flush して DELETE を先に DB へ確定させる。
        //   user_roles には uq_user_roles_user_scope(user_id, scope_key) のユニーク制約がある
        //   （scope_key は organization_id / team_id から導出される生成列）。
        //   flush しないと Hibernate の write-behind が INSERT を先に発行し、
        //   同一 (user_id, scope_key) で旧行と衝突して DuplicateKeyException → 500 になる。
        if (current != null) {
            userRoleRepository.delete(current);
            userRoleRepository.flush();
        }
        // PR-RC: SUPPORTER は所属ロール（memberships だけ）で、user_roles に行を持たない（V60.010 で廃止済み）。
        // それ以外（ADMIN / DEPUTY_ADMIN / GUEST、暫定の MEMBER 行。F01.2 03「暫定で MEMBER 行を作る」）は従来どおり作る。
        if (!"SUPPORTER".equals(requestedRole.getName())) {
            var builder = UserRoleEntity.builder()
                    .userId(targetUserId)
                    .roleId(req.getRoleId());
            if ("TEAM".equals(scopeType)) {
                builder.teamId(scopeId);
            } else {
                builder.organizationId(scopeId);
            }
            userRoleRepository.save(builder.build());
        }

        // F00.5 §8.3 / EC-10（PR-RC）: 在籍の区分をロールにそろえる。実効ロールの解決は所属側の MEMBER を優先するため、
        // user_roles だけを書き換えると降格した人がメンバー限定の閲覧権限を持ち続ける。区分が変わるときは旧在籍を
        // leave_reason=TRANSFER で終え、新しい在籍行を作る（GUEST は在籍を持たない）。在籍の終了・開始のイベント
        // （降格は REMOVED・MembershipEndedEvent、開始は ASSIGNED）が認可キャッシュの世代・member_count・後始末を担う。
        // D-3T: 付け替えは changeRole の中に書く（新しい private の入口を増やさない）。終了は役職・ロールの Repository に
        // 触れない membership の窓口 endForRoleKindChange（役職の離任は membership ドメインの同一 TX リスナー）、開始は
        // 既存の関所 join（joinMembershipForRoleGrant と同じ経路）だけを使う。
        RoleKind targetKind = membershipKindForRole(requestedRole.getName());
        if (currentKind != targetKind) {
            if (currentKind != null) {
                membershipService.endForRoleKindChange(targetUserId, membershipScope, scopeId, targetKind, changedBy);
            }
            if (targetKind != null) {
                // 移行バックフィル以前の欠落データ（MEMBER の在籍なし）の補填もこの経路（従来の冪等 join と同じ）。
                MembershipCreateRequest joinReq = new MembershipCreateRequest();
                joinReq.setUserId(targetUserId);
                joinReq.setScopeType(membershipScope);
                joinReq.setScopeId(scopeId);
                joinReq.setRoleKind(targetKind);
                joinReq.setInvitedBy(changedBy);
                joinReq.setSource("ROLE_CHANGE");
                // 利用者はもともとスコープにいるので「参加」として外部へ知らせない
                joinReq.setJoinCause(MembershipJoinCause.ROLE_KIND_CHANGE);
                // memberships の合流点は判定結果だけを見る（membership の取引を role へ越境させない。D-3T）。
                PlatformAccountAffiliationPolicy.runJudged(
                        platformAccountAffiliationPolicy.judge(List.of(targetUserId)),
                        () -> membershipService.join(joinReq));
            }
        }
        rolePermissionCleanupService.removeMismatched(targetUserId, scopeId, scopeType, requestedRole.getName());

        log.info("ロール変更完了: scopeType={}, scopeId={}, userId={}, newRoleId={}, changedBy={}",
                scopeType, scopeId, targetUserId, req.getRoleId(), changedBy);

        // F02.2.1: メンバーシップ変更と組織管理者資格の喪失を通知する。
        eventPublisher.publishEvent(new MembershipChangedEvent(
                targetUserId, scopeType, scopeId, MembershipChangedEvent.ChangeType.CHANGED, false,
                membershipScope == ScopeType.ORGANIZATION && currentAdmin && !requestedAdmin));

        // 監査ログ用イベント発行
        if ("TEAM".equals(scopeType)) {
            eventPublisher.publishEvent(new TeamMemberAuditEvent(
                    changedBy, targetUserId, scopeId, TeamMemberAuditEvent.SubType.ROLE_CHANGED));
        } else if ("ORGANIZATION".equals(scopeType)) {
            eventPublisher.publishEvent(new OrganizationMemberAuditEvent(
                    changedBy, targetUserId, scopeId, OrganizationMemberAuditEvent.SubType.ROLE_CHANGED));
        }
    }

    /**
     * メンバーを除名する。最後のADMIN保護チェック付き。
     */
    @Transactional
    public void removeMember(Long scopeId, String scopeType, Long targetUserId, Long operatorUserId) {
        lockUsers(operatorUserId, targetUserId);
        lockTeamRowBeforeRoleRevoke(scopeId, scopeType);
        // 束1 権限昇格根治（Service 層二重防御）: 操作者が当該スコープの ADMIN/DEPUTY_ADMIN であることを要求。
        requireActorAdmin(scopeId, scopeType, operatorUserId);

        UserRoleEntity current = findUserRole(targetUserId, scopeId, scopeType)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));

        // CMP-261211-1354（マスター裁定 2026-12-15）: 権限グループの割当を 1 件でも持つメンバーの除名は ADMIN だけ
        // （ロール変更・ブロックと同じ条件。DEPUTY_ADMIN が ADMIN の委譲を除名で剥がせないように）。
        // 割当の無いメンバーの除名は従来どおり ADMIN/DEPUTY_ADMIN。副作用（delete / 割当除去）より前に判定する。
        requireActorScopeAdminIfTargetHasAssignments(scopeId, scopeType, targetUserId, operatorUserId);

        // 規則 B（CMP-261225-1332）: ADMIN・別の DEPUTY_ADMIN の除名は ADMIN だけ（DEPUTY_ADMIN は ROLE_022）。
        // 最後の管理者の判定（ROLE_004）より前に置き、ADMIN の人数を漏らさない。自分自身の除名は退会と同じく対象外。
        requireActorMayRevokePrivilegedTarget(scopeId, scopeType, targetUserId, Optional.of(current), operatorUserId);

        // 最後のADMIN保護
        checkLastAdmin(scopeId, scopeType, current);

        userRoleRepository.delete(current);
        userRoleRepository.flush();
        rolePermissionCleanupService.removeMismatched(targetUserId, scopeId, scopeType, null);
        log.info("メンバー除名完了: scopeType={}, scopeId={}, userId={}", scopeType, scopeId, targetUserId);

        // F00.5 認可基盤: memberships の在籍も同時に終了させる（在籍が認可の真実の源）。
        leaveMembershipForRoleRevoke(targetUserId, scopeId, scopeType, LeaveReason.REMOVED, operatorUserId);
    }

    /**
     * メンバーを除名する（最後のADMIN保護チェックをスキップ）。
     *
     * <p><b>⚠️ AccountPurgeService 等の管理者操作専用。通常の API からは呼ばないこと。</b></p>
     *
     * <p>本メソッドは {@link #removeMember(Long, String, Long, Long)} と同等のロジックを実行するが、
     * {@link #checkLastAdmin(Long, String, UserRoleEntity)} を呼ばないため、
     * 「最後の ADMIN を除名」しても {@link RoleErrorCode#ROLE_004} を投げない。
     * 退会済ユーザーの 30 日後物理削除（{@code AccountPurgeService#purgeUser}）の経路で
     * {@code RolePurgeEventListener} から呼び出される安全弁メソッド。</p>
     *
     * <p>呼び出し後は対象スコープが ADMIN 不在状態になる可能性があるため、
     * 別途運用通知バッチで検出し、SYSTEM_ADMIN または夜次承継バッチで是正する設計
     * （設計書: {@code docs/architecture/account_purge_last_admin_succession.md} §4.1 / §6 Phase α-1）。</p>
     *
     * <p>通常版 {@code removeMember} と同様に {@link MembershipChangedEvent#REMOVED} を発火する。</p>
     *
     * @param scopeId      スコープID（チームID or 組織ID）
     * @param scopeType    スコープ種別（{@code TEAM} or {@code ORGANIZATION}）
     * @param targetUserId 除名対象のユーザーID
     * @throws BusinessException 対象ユーザーが当該スコープに所属していない場合（{@link RoleErrorCode#ROLE_001}）
     */
    @Transactional
    public void removeMemberWithoutAdminCheck(Long scopeId, String scopeType, Long targetUserId) {
        lockUsers(targetUserId);
        adminRoleMutationLockService.lockScopeAdminRowsAfterUsersLocked(scopeId, scopeType);
        UserRoleEntity current = findUserRoleForUpdate(targetUserId, scopeId, scopeType)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));

        // checkLastAdmin はあえて呼ばない（安全弁メソッドの本質）

        userRoleRepository.delete(current);
        userRoleRepository.flush();
        rolePermissionCleanupService.removeMismatched(targetUserId, scopeId, scopeType, null);
        log.warn("メンバー除名完了（ADMIN保護バイパス）: scopeType={}, scopeId={}, userId={}",
                scopeType, scopeId, targetUserId);

        // F00.5 認可基盤: memberships の在籍も同時に終了させる（在籍が認可の真実の源）。
        // 本メソッドは ADMIN 保護をバイパスする安全弁だが、直前の user_roles 削除を flush 済みのため
        // membership 側の最後の ADMIN 保護（user_roles 参照）も同様に発火せず、保護バイパスの性質を保つ。
        // F06.4.1 §8: 本メソッドの呼出元は退会処理（AccountPurge → RolePurgeScopeExecutor・孤児補正バッチ）の
        // 内部経路だけなので、加入期間の終了理由に ACCOUNT_WITHDRAWAL を明示する（leaveReason=REMOVED は通常除名と
        // 同じため推測に使わない）。終了本体は MembershipService#leave に委譲し、在籍行が無ければ
        // leaveMembershipForRoleRevoke と同じく MembershipChangedEvent(REMOVED) を補填発火する。
        // 対象 user は冒頭で行ロック済みなので、在籍行 ID の取得から終了までの間に他の終了は割り込まない。
        ScopeType membershipScope = "TEAM".equals(scopeType) ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        Optional<Long> activeMembershipId =
                membershipService.findActiveMembershipIdForUpdate(targetUserId, membershipScope, scopeId);
        if (activeMembershipId.isPresent()) {
            MembershipLeaveRequest withdrawal = new MembershipLeaveRequest();
            withdrawal.setLeaveReason(LeaveReason.REMOVED);
            withdrawal.setEndCause(MembershipEndCause.ACCOUNT_WITHDRAWAL);
            membershipService.leave(activeMembershipId.get(), withdrawal);
        } else {
            eventPublisher.publishEvent(new MembershipChangedEvent(
                    targetUserId, scopeType, scopeId, MembershipChangedEvent.ChangeType.REMOVED));
        }
    }

    /**
     * ユーザーが自主退会する。最後のADMIN保護チェック付き。
     */
    @Transactional
    public void leaveScope(Long userId, Long scopeId, String scopeType) {
        lockUsers(userId);
        lockTeamRowBeforeRoleRevoke(scopeId, scopeType);
        Optional<UserRoleEntity> currentRole = findUserRole(userId, scopeId, scopeType);
        if (currentRole.isEmpty()) {
            ScopeType membershipScope = "TEAM".equals(scopeType)
                    ? ScopeType.TEAM : ScopeType.ORGANIZATION;
            // CMP-261001-0835 AC-11: 応援者（SUPPORTER）の /me はフォロー解除 API への案内のため 422。
            // user_roles 削除・membership 退会のいずれも行う前に判定する（SUPPORTER は user_roles を持たない前提）。
            if (membershipService.findActiveRoleKind(userId, membershipScope, scopeId)
                    .filter(roleKind -> roleKind == RoleKind.SUPPORTER)
                    .isPresent()) {
                throw new BusinessException(RoleErrorCode.ROLE_015);
            }
            boolean left = membershipService.leaveMemberByUserAndScope(userId, membershipScope, scopeId);
            if (!left) {
                throw new BusinessException(RoleErrorCode.ROLE_001);
            }
            log.info("スコープ退会完了（membershipのみ）: scopeType={}, scopeId={}, userId={}",
                    scopeType, scopeId, userId);
            return;
        }
        UserRoleEntity current = currentRole.get();

        // 最後のADMIN保護
        checkLastAdmin(scopeId, scopeType, current);

        userRoleRepository.delete(current);
        userRoleRepository.flush();
        rolePermissionCleanupService.removeMismatched(userId, scopeId, scopeType, null);
        log.info("スコープ退会完了: scopeType={}, scopeId={}, userId={}", scopeType, scopeId, userId);

        // F00.5 認可基盤: memberships の在籍も同時に終了させる（在籍が認可の真実の源）。
        leaveMembershipForRoleRevoke(userId, scopeId, scopeType, LeaveReason.SELF, null);
    }

    /**
     * 指定組織に所属する（user_roles で organization_id が一致する）チーム ID 一覧を返す。
     *
     * <p>他ドメイン（例: advertising の広告非表示ゲート F09.19.2）が {@code role} ドメインの
     * {@code UserRoleRepository} を直接注入することを避けるための Service 経路（D-3 ArchUnit 準拠:
     * {@code @Transactional} クラスは別ドメイン Repository に直接依存しない）。プリミティブ
     * （{@code List<Long>}）のみを返し Entity を漏らさない。</p>
     *
     * @param organizationId 対象組織 ID
     * @return 当該組織配下のチーム ID 一覧
     */
    public List<Long> getTeamIdsByOrganizationId(Long organizationId) {
        return userRoleRepository.findTeamIdsByOrganizationId(organizationId);
    }

    /**
     * 2ユーザーが共通のチームに所属しているかを返す。
     *
     * <p>他ドメイン（例: favorite ドメインの著者お気に入り表示可否判定）が {@code role} ドメインの
     * {@code UserRoleRepository} を直接注入することを避けるための Service 経路（D-3 ArchUnit 準拠:
     * クラスは別ドメイン Repository に直接依存しない）。所属チームの共有可否はロール割当
     * （{@code user_roles}）が正本のため、本ドメインの Service で薄く包んで公開する。</p>
     *
     * @param userId1 対象ユーザー1
     * @param userId2 対象ユーザー2
     * @return 共通のチームに所属していれば true
     */
    public boolean existsSharedTeam(Long userId1, Long userId2) {
        return userRoleRepository.existsSharedTeam(userId1, userId2);
    }

    /**
     * 閲覧者と active な TEAM / ORGANIZATION 在籍を共有する対象ユーザーを一括解決する。
     *
     * @param viewerUserId 閲覧者
     * @param ownerUserIds 個人札 owner 候補
     * @return 共通所属を持つ owner ID 集合
     */
    public java.util.Set<Long> findUserIdsSharingAffiliation(
            Long viewerUserId, java.util.Collection<Long> ownerUserIds) {
        if (viewerUserId == null || ownerUserIds == null || ownerUserIds.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.LinkedHashSet<>(
                userRoleRepository.findOwnerIdsSharingAffiliation(viewerUserId, ownerUserIds));
    }

    /**
     * 指定組織の ADMIN ロールを持つユーザー ID 一覧を返す。
     *
     * <p>他ドメイン（例: notification.credit の残高マイナスアラート通知先解決）が
     * {@code role} ドメインの {@code UserRoleRepository} を直接注入することを避けるための
     * Service 経路（D-5 ArchUnit 準拠: クラスは別ドメイン Repository に直接依存しない）。
     * プリミティブ（{@code List<Long>}）のみを返し Entity を漏らさない。</p>
     *
     * @param organizationId 対象組織 ID
     * @return 当該組織の ADMIN ユーザー ID 一覧
     */
    public List<Long> getAdminUserIdsByOrganizationId(Long organizationId) {
        return userRoleRepository.findAdminUserIdsByOrganizationId(organizationId);
    }

    /**
     * 指定組織で指定 Permission を保有するユーザー ID 一覧を返す（CMP-260910-1555）。
     *
     * <p>{@link #getAdminUserIdsByOrganizationId} と同じ趣旨の D-5 準拠 Service 経路。
     * {@code shiftbudget} ドメインの通知配送リスナーが「予算管理者（BUDGET_ADMIN 保有者）」を
     * 解決するために使う。プリミティブ（{@code List<Long>}）のみを返し Entity を漏らさない。</p>
     *
     * @param organizationId 対象組織 ID
     * @param permissionName Permission 名（例: {@code BUDGET_ADMIN}）
     * @return 当該 Permission を保有するユーザー ID 一覧
     */
    public List<Long> getUserIdsByOrganizationIdAndPermissionName(Long organizationId, String permissionName) {
        return userRoleRepository.findUserIdsByOrganizationIdAndPermissionName(organizationId, permissionName);
    }

    /**
     * 指定チームの ADMIN/DEPUTY_ADMIN ユーザー ID 一覧を返す（柱③-A・CMP-260901-1538）。
     *
     * <p>{@link #getAdminUserIdsByOrganizationId} と同じ趣旨（D-5 ArchUnit 準拠）。既存の
     * {@code findAdminUserIdsByTeamIds}（複数チーム一括版）を単一チームで呼ぶことで
     * 新規ネイティブクエリを追加しない。</p>
     *
     * @param teamId 対象チーム ID
     * @return 当該チームの ADMIN/DEPUTY_ADMIN ユーザー ID 一覧
     */
    public List<Long> getAdminUserIdsByTeamId(Long teamId) {
        return userRoleRepository.findAdminUserIdsByTeamIds(List.of(teamId));
    }

    /**
     * 指定チームの「ADMIN、または指定権限を持つ DEPUTY_ADMIN」のユーザー ID 一覧を返す。
     *
     * <p>シフト変更依頼の管理者宛通知（ADMIN ＋ MANAGE_SHIFTS を持つ DEPUTY_ADMIN）の受信者解決用。
     * 所属中の ADMIN（{@code findActiveAdminUserIdsByTeamId}。ロールだけ残って退会済みの ADMIN は除く）と
     * {@code findDeputyAdminUserIdsByTeamIdAndPermission}（権限を持つ DEPUTY_ADMIN。ロール定義・
     * 権限グループの両経路、チーム所属中のみ）を合わせる。既存の {@code findAdminUserIdsByTeamId}
     * （他の呼び出し元あり）の挙動は変えない。
     * 宛先は引数のチームの管理者だけで、他チームの管理者は含まれない。</p>
     *
     * @param teamId         対象チーム ID
     * @param permissionName 副管理者に要求する権限名（例: {@code "MANAGE_SHIFTS"}）
     * @return 重複のない受信者のユーザー ID 一覧
     */
    public List<Long> getAdminAndPermittedDeputyUserIdsByTeamId(Long teamId, String permissionName) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(
                userRoleRepository.findActiveAdminUserIdsByTeamId(teamId));
        ids.addAll(userRoleRepository.findDeputyAdminUserIdsByTeamIdAndPermission(teamId, permissionName));
        return new ArrayList<>(ids);
    }

    /**
     * 指定組織の「ADMIN、または指定権限を持つ DEPUTY_ADMIN」のユーザー ID 一覧を返す
     * （CMP-261207-0834。{@link #getAdminAndPermittedDeputyUserIdsByTeamId} の組織版）。
     *
     * <p>ブログの掲載申請の管理者宛通知（ADMIN ＋ {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN）の受信者解決用。
     * {@link #getAdminUserIdsByOrganizationId} は名前に反して ADMIN と DEPUTY_ADMIN を権限で絞らずに返すため使えない。
     * 所属中の ADMIN と、権限を持つ所属中の DEPUTY_ADMIN（判定は認可の門の組織経路と同一）を合わせる。
     * 宛先は引数の組織の管理者だけで、配下チーム・他組織の管理者は含まれない。宛先の人数に依らず 2 クエリ。</p>
     *
     * @param organizationId 対象組織 ID
     * @param permissionName 副管理者に要求する権限名（例: {@code "MANAGE_CONTENT"}）
     * @return 重複のない受信者のユーザー ID 一覧
     */
    public List<Long> getAdminAndPermittedDeputyUserIdsByOrganizationId(Long organizationId, String permissionName) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(
                userRoleRepository.findActiveAdminUserIdsByOrganizationId(organizationId));
        ids.addAll(userRoleRepository.findDeputyAdminUserIdsByOrganizationIdAndPermission(organizationId,
                permissionName));
        return new ArrayList<>(ids);
    }

    /**
     * 指定チームの「ADMIN、または指定権限を権限グループで委任された DEPUTY_ADMIN」のユーザー ID 一覧
     * （CMP-261224-1218。{@link #getAdminAndPermittedDeputyUserIdsByTeamId} と違い副管理者の既定付与を数えない）。
     */
    public List<Long> getAdminAndDelegatedDeputyUserIdsByTeamId(Long teamId, String permissionName) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(
                userRoleRepository.findActiveAdminUserIdsByTeamId(teamId));
        ids.addAll(userRoleRepository.findDelegatedDeputyAdminUserIdsByTeamId(teamId, permissionName));
        return new ArrayList<>(ids);
    }

    /** {@link #getAdminAndDelegatedDeputyUserIdsByTeamId} の組織版。 */
    public List<Long> getAdminAndDelegatedDeputyUserIdsByOrganizationId(Long organizationId, String permissionName) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>(
                userRoleRepository.findActiveAdminUserIdsByOrganizationId(organizationId));
        ids.addAll(userRoleRepository.findDelegatedDeputyAdminUserIdsByOrganizationId(organizationId,
                permissionName));
        return new ArrayList<>(ids);
    }

    /**
     * 指定チームで指定ロールを持つユーザー ID 一覧を返す。
     *
     * <p>Issue #2834 / CMP-056 第1群ロットB で追加。{@code social} ドメインの通知配送リスナー
     * （{@code TeamFriendNotificationListener}）が両チームの ADMIN を解決するために使う。
     * {@link #getAdminUserIdsByOrganizationId} と同じ趣旨で、他ドメインが {@code role} ドメインの
     * {@code UserRoleRepository} を直接注入することを避けるための Service 経路
     * （D-5 ArchUnit 準拠）。プリミティブ（{@code List<Long>}）のみを返し Entity を漏らさない。</p>
     *
     * @param teamId   対象チーム ID
     * @param roleName ロール名（例: {@code "ADMIN"}）
     * @return 当該チームで当該ロールを持つユーザー ID 一覧
     */
    public List<Long> getUserIdsByTeamIdAndRoleName(Long teamId, String roleName) {
        return userRoleRepository.findUserIdsByTeamIdAndRoleName(teamId, roleName);
    }

    /**
     * 指定チームの在籍中 MEMBER（現役の候補資格を満たす者。SUPPORTER・GUEST・退会者を除く）の
     * ユーザー ID 一覧を返す。
     *
     * <p>shift の提出状況サマリーが、提出対象メンバーの列挙を {@code UserRoleRepository} の直参照ではなく
     * Service 経由で行うための窓口（CMP-260923-0954 W1 Codex検分1巡目 P2）。
     * {@code findMemberCandidateIdsByTeam} への委譲のみで、範囲は従来と同一。</p>
     *
     * @param teamId 対象チーム ID
     * @return 候補メンバーのユーザー ID（加入順）
     */
    public List<Long> getMemberCandidateUserIdsByTeamId(Long teamId) {
        return userRoleRepository.findMemberCandidateIdsByTeam(teamId);
    }

    /**
     * 指定組織で指定ロールを持つユーザー ID 一覧を返す（{@link #getUserIdsByTeamIdAndRoleName} の ORG 版）。
     *
     * <p>柱③-B 請求担当引継（CMP-260901-1538・Codex検分2巡目 P1-1）で追加。
     * {@link #getAdminUserIdsByOrganizationId} は名前に反して ADMIN と DEPUTY_ADMIN の
     * <b>両方</b>を返すため、設計書 §5.6 の「当該スコープの ADMIN ロールを持つユーザーのみ許可」を
     * 満たせない。ロール名を明示して厳密に絞るためのメソッドである。</p>
     *
     * @param organizationId 対象組織 ID
     * @param roleName       ロール名（例: {@code "ADMIN"}）
     * @return 当該組織で当該ロールを持つユーザー ID 一覧
     */
    public List<Long> getUserIdsByOrganizationIdAndRoleName(Long organizationId, String roleName) {
        return userRoleRepository.findUserIdsByOrganizationIdAndRoleName(organizationId, roleName);
    }

    /**
     * 指定スコープで指定ロールを持つ生存ユーザーの連絡先（ユーザーID・メール）一覧を返す。
     *
     * <p>Issue #2834 / CMP-056 第2群ロット1 で追加。{@code advertising} ドメインの
     * {@code OverdueInvoiceMarkRunner} が広告主組織の ADMIN 宛受信者を解決するために使う。
     * {@link #getUserIdsByTeamIdAndRoleName} と同じ趣旨で、他ドメインが {@code role} ドメインの
     * {@code UserRoleRepository} を直接注入することを避けるための Service 経路（D-3 / D-5 準拠）。
     * native クエリの {@code Object[]} は本メソッド内で DTO へ変換し、呼び出し側へ漏らさない。</p>
     *
     * @param scopeType スコープ種別（{@code TEAM} or {@code ORGANIZATION}）
     * @param scopeId   スコープID（チームID または 組織ID）
     * @param roleName  ロール名（例: {@code "ADMIN"}）
     * @return 当該スコープで当該ロールを持つ生存ユーザーの連絡先一覧
     */
    public List<ScopeRoleUserContact> getUserContactsByScopeAndRole(String scopeType, Long scopeId, String roleName) {
        return userRoleRepository.findUserIdAndEmailByScopeAndRole(scopeType, scopeId, roleName)
                .stream()
                .map(row -> new ScopeRoleUserContact(((Number) row[0]).longValue(), (String) row[1]))
                .toList();
    }

    /**
     * プラットフォームの SYSTEM_ADMIN ユーザーID一覧を返す（プラットフォーム通知の受信者解決用）。
     *
     * <p>Issue #2834 / CMP-056 第2群ロット1 で追加。用途・理由は
     * {@link #getUserContactsByScopeAndRole} と同じ（越境は Service 経由・D-3 / D-5 準拠）。</p>
     *
     * @return SYSTEM_ADMIN の生存ユーザーID一覧
     */
    public List<Long> getSystemAdminUserIds() {
        return userRoleRepository.findSystemAdminUserIds();
    }

    /**
     * ユーザーの有効権限リストを解決する。
     * ロール由来 + 権限グループ由来の統合リスト。
     *
     * <p>Phase 4-E: Valkey にて 5 分キャッシュ。同一クラス内から呼ぶ場合は必ず自己プロキシ
     * {@code self} を経由すること（{@code this.} だと Spring AOP を迂回してキャッシュが効かない。
     * issue #2544 で {@link #hasPermission} を自己プロキシ経由へ是正済み）。</p>     *
     * <p><b>戻り値を呼び出し側で変異させないこと（issue #2544）。</b>
     * 復元可能性のため不変コレクションをやめて可変の実装を返しているが、
     * これは「変更してよい」という意味ではない。test プロファイルの
     * {@code ConcurrentMapCacheManager} はキャッシュ済みの<b>同一インスタンス</b>を返すため、
     * 呼び出し側が {@code add}/{@code remove}/{@code put} するとキャッシュ本体が汚染され、
     * 以降の全呼び出し元が汚染後の値を受け取る（本番の Valkey は毎回デシリアライズするので
     * 症状が出ず、<b>テストと本番で挙動が食い違う</b>厄介な形になる）。
     * 加工が要る場合は必ずコピーしてから行うこと。</p>
     */
    @Cacheable(value = "role-permissions", keyGenerator = "rolePermissionCacheKeyGenerator")
    public List<String> resolveEffectivePermissions(Long userId, Long scopeId, String scopeType) {
        // 非アクティブ利用者は fail-closed。membership 未移行の既存 user_roles は引き続き有効な
        // 認可情報源なので、ここで direct membership を一律必須にしない。
        if (!userRoleRepository.isActiveUser(userId)) {
            return new ArrayList<>();
        }
        String userRoleName = findUserRole(userId, scopeId, scopeType)
                .flatMap(ur -> roleRepository.findById(ur.getRoleId()))
                .map(RoleEntity::getName)
                .orElse(null);
        String membershipRoleName = membershipService
                .findActiveRoleKind(userId, ScopeType.valueOf(scopeType), scopeId)
                .map(RoleKind::name).orElse(null);
        String effectiveRoleName = strongerRole(userRoleName, membershipRoleName);
        // 1. ロール由来の権限（N+1根治: permissionId をバッチ取得）
        List<String> rolePermissions = effectiveRoleName == null ? new ArrayList<>()
                : roleRepository.findByName(effectiveRoleName)
                .map(role -> {
                    List<Long> permissionIds = rolePermissionRepository.findByRoleId(role.getId())
                            .stream().filter(rp -> Boolean.TRUE.equals(rp.getIsDefault()))
                            .map(RolePermissionEntity::getPermissionId)
                            .collect(Collectors.toCollection(ArrayList::new));
                    return permissionIds.isEmpty() ? new ArrayList<PermissionEntity>()
                            : new ArrayList<>(permissionRepository.findByIdIn(permissionIds));
                })
                .orElseGet(ArrayList::new)
                .stream()
                .map(PermissionEntity::getName)
                .collect(Collectors.toCollection(ArrayList::new));

        // 2. 権限グループ由来の権限（N+1根治: permissionId をバッチ取得）
        List<PermissionGroupEntity> groups = findPermissionGroups(scopeId, scopeType);
        List<Long> groupIds = groups.stream().map(PermissionGroupEntity::getId)
                .collect(Collectors.toCollection(ArrayList::new));

        List<String> groupPermissions = new ArrayList<>();
        boolean hasMatchingGroupAssignment = false;
        if (!groupIds.isEmpty()) {
            List<UserPermissionGroupEntity> userGroups = userPermissionGroupRepository
                    .findByUserId(userId)
                    .stream()
                    .filter(ug -> groupIds.contains(ug.getGroupId()))
                    .collect(Collectors.toCollection(ArrayList::new));
            for (UserPermissionGroupEntity ug : userGroups) {
                PermissionGroupEntity group = groups.stream()
                        .filter(candidate -> candidate.getId().equals(ug.getGroupId()))
                        .findFirst().orElse(null);
                if (group == null || group.getTargetRole() == null
                        || !group.getTargetRole().name().equals(effectiveRoleName)) {
                    continue;
                }
                hasMatchingGroupAssignment = true;
                List<Long> pgpPermIds = permissionGroupPermissionRepository.findByGroupId(ug.getGroupId())
                        .stream().map(PermissionGroupPermissionEntity::getPermissionId)
                        .collect(Collectors.toCollection(ArrayList::new));
                if (!pgpPermIds.isEmpty()) {
                    permissionRepository.findByIdIn(pgpPermIds)
                            .stream().map(PermissionEntity::getName)
                            .forEach(groupPermissions::add);
                }
            }
        }

        // 3. 統合して重複排除
                // issue #2544 B 群: Stream#toList() の実体は java.util.ImmutableCollections$ListN であり、
                // RedisConfig の activateDefaultTyping(EVERYTHING) が埋め込む具象型 ID から復元できない
                // （既定コンストラクタが無い）。復元失敗は fail-open で WARN に握り潰され、
                // 「毎回ミスするだけの効かないキャッシュ」に静かに戻る。可変の ArrayList に集めること。
        // F01.2: ADMINはrole default、DEPUTYはgroupのみ、MEMBERはmatching group優先。
        if ("DEPUTY_ADMIN".equals(effectiveRoleName)) {
            return groupPermissions.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
        }
        if ("ADMIN".equals(effectiveRoleName)) {
            return rolePermissions.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
        }
        if ("MEMBER".equals(effectiveRoleName) && hasMatchingGroupAssignment) {
            return groupPermissions.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
        }
        if (!"ADMIN".equals(effectiveRoleName) && !"MEMBER".equals(effectiveRoleName)) {
            return new ArrayList<>();
        }

        if ("MEMBER".equals(effectiveRoleName)) {
            Long memberRoleId = roleRepository.findByName("MEMBER").map(RoleEntity::getId).orElse(null);
            if (memberRoleId != null) {
                Set<Long> memberCeilingPermissionIds = rolePermissionRepository.findByRoleId(memberRoleId)
                        .stream().map(RolePermissionEntity::getPermissionId).collect(Collectors.toSet());
                Map<Long, Boolean> overrides = teamRolePermissionRepository
                        .findByScopeTypeAndScopeIdAndRoleId(scopeType, scopeId, memberRoleId)
                        .stream()
                        .filter(override -> memberCeilingPermissionIds.contains(override.getPermissionId()))
                        .collect(Collectors.toMap(
                                TeamRolePermissionEntity::getPermissionId,
                                TeamRolePermissionEntity::getIsEnabled));
                if (!overrides.isEmpty()) {
                    Map<Long, String> permissionNames = permissionRepository.findByIdIn(
                                    new ArrayList<>(overrides.keySet()))
                            .stream().collect(Collectors.toMap(PermissionEntity::getId, PermissionEntity::getName));
                    overrides.forEach((permissionId, enabled) -> {
                        String permissionName = permissionNames.get(permissionId);
                        if (permissionName == null) {
                            return;
                        }
                        if (Boolean.TRUE.equals(enabled)) {
                            if (!rolePermissions.contains(permissionName)) {
                                rolePermissions.add(permissionName);
                            }
                        } else {
                            rolePermissions.remove(permissionName);
                        }
                    });
                }
            }
        }
        return rolePermissions.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * ユーザーが特定の権限を持っているかチェックする。
     *
     * <p>issue #2544: 旧実装は {@code this.resolveEffectivePermissions(...)} と自己呼び出ししており、
     * Spring AOP プロキシを通らないため {@code role-permissions} キャッシュが
     * <b>認可判定の主経路で一度も発火していなかった</b>（権限チェックのたびに N クエリ）。
     * 自己プロキシ {@link #self} 経由に変更してキャッシュを実際に効かせる。</p>
     *
     * <p>キャッシュキーは {@code userId} / {@code scopeType} / {@code scopeId} を完全に含むため、
     * 別ユーザー・別スコープのエントリへヒットすることはない
     * （キャッシュの内側に認可ゲートを持ち込んでいない＝issue #2496 の「第三の型」に該当しない）。
     * ロール変更・除名・退会時はスコープ世代を進め、旧キーを論理的に到達不能にする。</p>
     */
    public boolean hasPermission(Long userId, Long scopeId, String scopeType, String permissionName) {
        return self.resolveEffectivePermissions(userId, scopeId, scopeType).contains(permissionName);
    }

    /**
     * オーナー（ADMIN）権限を譲渡する。
     * 現オーナーは MEMBER にダウングレードされ、対象ユーザーが ADMIN に昇格する。
     *
     * <p>変更イベントによりスコープ世代を進め、両ユーザーを含む旧世代キャッシュを無効化する。</p>
     *
     * @param scopeId      スコープID（チームID or 組織ID）
     * @param scopeType    スコープ種別（TEAM or ORGANIZATION）
     * @param currentUserId 現オーナーのユーザーID
     * @param targetUserId  譲渡先ユーザーID
     */
    @Transactional
    public void transferOwnership(Long scopeId, String scopeType, Long currentUserId, Long targetUserId) {
        Map<Long, UserState> lockedUserStates = userRowLockService.lockAll(currentUserId, targetUserId);
        // 運営アカウント（SYSTEM_ADMIN）はテナントに所属できない（戦役 Z-A PR2）。
        platformAccountAffiliationPolicy.assertAffiliatable(targetUserId);
        if (currentUserId.equals(targetUserId)) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }
        if (lockedUserStates.get(targetUserId) != UserState.ACTIVE) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }

        List<Long> lockedAdminUserIds =
                adminRoleMutationLockService.lockScopeAdminRowsAfterUsersLocked(scopeId, scopeType);

        // 現ユーザーが ADMIN であることを確認
        UserRoleEntity currentUserRole = findUserRoleForUpdate(currentUserId, scopeId, scopeType)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));
        if (!lockedAdminUserIds.contains(currentUserId)) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }

        // 外側transactionのRR snapshotに依存しないlocking current readで在籍を確認する。
        Optional<UserRoleEntity> targetUserRole = findUserRoleForUpdate(targetUserId, scopeId, scopeType);
        ScopeType membershipScope = "TEAM".equals(scopeType) ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        boolean targetIsMember = targetUserRole.isPresent()
                || membershipService.isActiveMemberForUpdate(targetUserId, membershipScope, scopeId);
        if (!targetIsMember) {
            throw new BusinessException(RoleErrorCode.ROLE_001);
        }

        // ADMIN ロールと MEMBER ロールを取得
        RoleEntity adminRole = roleRepository.findById(currentUserRole.getRoleId())
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));
        RoleEntity memberRole = roleRepository.findByName("MEMBER")
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));

        // 対象ユーザーを ADMIN に昇格
        // delete→save が同一 scope_key を再挿入するため flush で DELETE を先に確定させる
        // （uq_user_roles_user_scope ユニーク制約の衝突回避。詳細は changeRole 参照）。
        // memberships 専属の素メンバー（user_roles 行なし）は削除対象が無いためスキップする。
        targetUserRole.ifPresent(existing -> {
            userRoleRepository.delete(existing);
            userRoleRepository.flush();
        });
        var newAdminBuilder = UserRoleEntity.builder()
                .userId(targetUserId)
                .roleId(adminRole.getId())
                .grantedBy(currentUserId);
        if ("TEAM".equals(scopeType)) {
            newAdminBuilder.teamId(scopeId);
        } else {
            newAdminBuilder.organizationId(scopeId);
        }
        userRoleRepository.save(newAdminBuilder.build());

        // 現オーナーを MEMBER にダウングレード
        userRoleRepository.delete(currentUserRole);
        userRoleRepository.flush();
        var demotedBuilder = UserRoleEntity.builder()
                .userId(currentUserId)
                .roleId(memberRole.getId());
        if ("TEAM".equals(scopeType)) {
            demotedBuilder.teamId(scopeId);
        } else {
            demotedBuilder.organizationId(scopeId);
        }
        userRoleRepository.save(demotedBuilder.build());
        rolePermissionCleanupService.removeMismatched(currentUserId, scopeId, scopeType, "MEMBER");
        rolePermissionCleanupService.removeMismatched(targetUserId, scopeId, scopeType, null);

        log.info("オーナー譲渡完了: scopeType={}, scopeId={}, from={}, to={}",
                scopeType, scopeId, currentUserId, targetUserId);

        // F00.5 認可基盤根治（防御補填）: 譲渡の当事者両名は本来既に memberships に在籍済みのはずだが、
        // 移行バックフィル以前の欠落データ対策として双方に冪等 join を補填する。
        // join は既存アクティブ membership があれば何もしない（冪等）ため無害。
        // 既存在籍時 join はイベントを発火しないため、昇格/降格の通知は従来通り下記 CHANGED で担う。
        joinMembershipForRoleGrant(targetUserId, scopeId, scopeType, currentUserId, "OWNERSHIP_TRANSFER");
        joinMembershipForRoleGrant(currentUserId, scopeId, scopeType, currentUserId, "OWNERSHIP_TRANSFER");

        // F02.2.1: メンバーシップ変更イベントを発火（ダッシュボードキャッシュ無効化用）
        // 対象ユーザーは新規 ADMIN 昇格、現オーナーは MEMBER ダウングレード
        eventPublisher.publishEvent(new MembershipChangedEvent(
                targetUserId, scopeType, scopeId, MembershipChangedEvent.ChangeType.CHANGED));
        eventPublisher.publishEvent(new MembershipChangedEvent(
                currentUserId, scopeType, scopeId, MembershipChangedEvent.ChangeType.CHANGED, false,
                membershipScope == ScopeType.ORGANIZATION));
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    /**
     * スコープタイプに応じてユーザーロールを検索する。
     */
    private Optional<UserRoleEntity> findUserRole(Long userId, Long scopeId, String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return userRoleRepository.findByUserIdAndTeamId(userId, scopeId);
        }
        return userRoleRepository.findByUserIdAndOrganizationId(userId, scopeId);
    }

    private String strongerRole(String first, String second) {
        if (first == null) return second;
        if (second == null) return first;
        return rolePriority(first) >= rolePriority(second) ? first : second;
    }

    private int rolePriority(String role) {
        return switch (role) {
            case "SYSTEM_ADMIN" -> 100;
            case "ADMIN" -> 90;
            case "DEPUTY_ADMIN" -> 80;
            case "MEMBER" -> 50;
            case "GUEST" -> 10;
            default -> 0;
        };
    }

    /**
     * CMP-261124-0159: チームの除名・自主退会は、ロール行・在籍行を変える前にチーム行を {@code FOR SHARE} で取り、非公開化
     * （チーム行 FOR UPDATE → 在籍行 → user_roles の GUEST 削除）と直列化する（F01.2 03 のロック順: users → teams →
     * user_roles・memberships）。user_roles を先に消してから在籍行をロックすると、非公開化と逆順になり循環待ちになる。
     * 利用者行のロックの直後、スナップショットを作る読み取りより前に呼ぶ（以後の読み取りは非公開化の確定後の状態を見る）。
     */
    private void lockTeamRowBeforeRoleRevoke(Long scopeId, String scopeType) {
        if ("TEAM".equals(scopeType)) {
            membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(scopeId);
        }
    }

    /** F01.2: role変更・離脱後に不適格なpermission group割当を同一Txで除去する。 */
    private void lockUsers(Long... userIds) {
        userRowLockService.lockAll(userIds);
    }

    /**
     * スコープに応じてパーミッショングループを検索する。
     */
    private List<PermissionGroupEntity> findPermissionGroups(Long scopeId, String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return permissionGroupRepository.findByTeamId(scopeId);
        }
        return permissionGroupRepository.findByOrganizationId(scopeId);
    }

    /** ロール名に対応する在籍の区分（SUPPORTER → SUPPORTER、GUEST → 在籍なし、それ以外の権限ロール → MEMBER）。PR-RC。 */
    private static RoleKind membershipKindForRole(String roleName) {
        if ("SUPPORTER".equals(roleName)) {
            return RoleKind.SUPPORTER;
        }
        if ("GUEST".equals(roleName)) {
            return null;
        }
        return RoleKind.MEMBER;
    }

    /**
     * F00.5 認可基盤根治: 権限ロール付与に伴い memberships へ MEMBER として入会させる。
     *
     * <p>権限ロール（ADMIN/DEPUTY_ADMIN/MEMBER）の付与・変更・譲渡では、認可の真実の源である
     * memberships に在籍行が必要となる。本ヘルパーは {@link MembershipService#join} を冪等に呼び出し、
     * 在籍行が無ければ作成、既にあれば何もしない。membership の role_kind は在籍有無のみを表すため
     * 常に {@link RoleKind#MEMBER} とし、権限の細分は user_roles 側が担う。</p>
     *
     * <p>ここで作られる在籍行は、本来あるはずの行の補填（BACKFILL）であり、「参加」として外部へ知らせない。</p>
     */
    private void joinMembershipForRoleGrant(Long userId, Long scopeId, String scopeType,
                                            Long invitedBy, String source) {
        MembershipCreateRequest req = memberJoinRequest(
                userId, scopeId, scopeType, invitedBy, source, MembershipJoinCause.BACKFILL);
        // memberships の合流点は判定結果だけを見る（membership の取引を role へ越境させない。D-3T）。
        // role の取引の中なので、ここで判定してから呼ぶ。
        PlatformAccountAffiliationPolicy.runJudged(
                platformAccountAffiliationPolicy.judge(List.of(userId)), () -> membershipService.join(req));
    }

    /** 権限ロールの付与に伴う MEMBER 在籍の入会リクエスト。 */
    private static MembershipCreateRequest memberJoinRequest(Long userId, Long scopeId, String scopeType,
                                                             Long invitedBy, String source,
                                                             MembershipJoinCause joinCause) {
        MembershipCreateRequest req = new MembershipCreateRequest();
        req.setUserId(userId);
        req.setScopeType("TEAM".equals(scopeType) ? ScopeType.TEAM : ScopeType.ORGANIZATION);
        req.setScopeId(scopeId);
        req.setRoleKind(RoleKind.MEMBER);
        req.setInvitedBy(invitedBy);
        req.setSource(source);
        req.setJoinCause(joinCause);
        return req;
    }

    /**
     * F00.5 認可基盤: 権限ロール剥奪（除名・退会）に伴い memberships の在籍を終了させる。
     *
     * <p>認可の真実の源は memberships（{@code AccessControlService.isMember} /
     * {@code findAffiliatedScopeIds} はいずれも {@code left_at IS NULL} のみを在籍とみなす）。
     * 除名・退会では {@code user_roles} の削除と同一トランザクション内で {@code left_at} を確定させ、
     * 両系統が常に同時に成立するようにする（片方だけ成功する状態を作らない）。
     * {@link #joinMembershipForRoleGrant} の対称処理であり、退会の実処理は
     * {@link MembershipService#leaveByUserAndScope} に委譲する（本クラスで独自実装しない）。</p>
     *
     * <p>{@code MembershipChangedEvent(REMOVED)} は委譲先が発火するため、本メソッドは
     * <b>アクティブ membership が無く委譲先が何もしなかった場合に限り</b>同イベントを補填発火する。
     * これによりダッシュボードキャッシュ無効化・メンバー数減算の通知は、在籍行の有無に関わらず
     * ちょうど 1 回だけ発火する。</p>
     *
     * <p>本メソッドは role ドメインから membership ドメインの Service を呼ぶ越境呼び出しである
     * （CLAUDE.md 原則 5）。Repository は直接参照せず Service 窓口経由に限定し、
     * 将来のイベント駆動化候補として記録する。</p>
     */
    private void leaveMembershipForRoleRevoke(Long userId, Long scopeId, String scopeType,
                                              LeaveReason leaveReason, Long removedBy) {
        ScopeType scope = "TEAM".equals(scopeType) ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        boolean ended = membershipService.leaveByUserAndScope(userId, scope, scopeId, leaveReason, removedBy);
        if (!ended) {
            // F02.2.1: メンバーシップ変更イベントを発火（ダッシュボードキャッシュ無効化用）。
            eventPublisher.publishEvent(new MembershipChangedEvent(
                    userId, scopeType, scopeId, MembershipChangedEvent.ChangeType.REMOVED));
        }
    }

    /**
     * 最後のADMINを除名・変更できないよう保護する。
     */
    private void checkLastAdmin(UserRoleEntity current, List<Long> lockedAdminUserIds) {
        if (isAdminRole(current)) {
            // 一般メンバーの変更・離脱まで全scope共通ロックで直列化しない。
            // ADMINを実際に減らすtransactionだけが同じ定義行を取り、判定を直列化する。
            if (lockedAdminUserIds.size() <= 1) {
                throw new BusinessException(RoleErrorCode.ROLE_004);
            }
        }
    }

    private void checkLastAdmin(Long scopeId, String scopeType, UserRoleEntity current) {
        if (isAdminRole(current)) {
            checkLastAdmin(current,
                    adminRoleMutationLockService.lockScopeAdminRowsAfterUsersLocked(scopeId, scopeType));
        }
    }

    private boolean isAdminRole(UserRoleEntity userRole) {
        return roleRepository.findById(userRole.getRoleId())
                .map(role -> "ADMIN".equals(role.getName()))
                .orElse(false);
    }

    private Optional<UserRoleEntity> findUserRoleForUpdate(Long userId, Long scopeId, String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return userRoleRepository.findByUserIdAndTeamIdForUpdate(userId, scopeId);
        }
        return userRoleRepository.findByUserIdAndOrganizationIdForUpdate(userId, scopeId);
    }

    /**
     * ADMIN 行を ID 順でロックし、最後の ADMIN 判定を同時 mutation から保護する。
     *
     * <p>ADMINを実際に減らす transaction に限り、対象スコープの ADMIN 行だけでなく、
     * 必ず存在する ADMIN ロール定義も悲観ロックする。これにより DB の実行計画にかかわらず、
     * 二つの transaction が同時に最後の ADMIN 判定を通過することを防ぐ。
     * 判定には通常の COUNT を使わず、このロック読み取りが返した最新行数を使う。
     * MySQL REPEATABLE READ の通常読み取りはロック待機前の snapshot を再利用し得るためである。</p>
     */

    /**
     * F00.5 フェーズ 3 — {@code user_roles} のうち、対応する {@code memberships} のアクティブ行が
     * 存在しない件数を返す（write-path 移行漏れの再発兆候）。
     *
     * <p>{@link com.mannschaft.app.membership.batch.MembershipConsistencyChecker} が membership
     * ドメインから role ドメインのデータを参照するための Service 窓口。CrossDomainRepositoryDependencyArchTest
     * が禁止する「他ドメインの Repository を直接注入・参照する」ことを避けるため、role ドメイン内部の
     * {@code UserRoleRepository} は本サービスの外へ出さない。</p>
     */
    public long countUserRolesOnlyDiff() {
        return userRoleRepository.countOnlyInUserRoles();
    }

    /**
     * {@link #countUserRolesOnlyDiff()} が検出した差分のサンプルを {@code pageable} の pageSize 件まで返す。
     * role ドメイン内部の Repository 射影（{@code UserRoleRepository.OnlyInUserRolesRow}）はドメイン境界を
     * 越えて公開せず、{@link UserRoleOnlyDiffRow} DTO に詰め替えて返す。
     */
    public List<UserRoleOnlyDiffRow> sampleUserRolesOnlyDiff(Pageable pageable) {
        return userRoleRepository.sampleOnlyInUserRoles(pageable).stream()
                .map(row -> new UserRoleOnlyDiffRow(row.getUserId(), row.getScopeType(), row.getScopeId()))
                .toList();
    }
}
