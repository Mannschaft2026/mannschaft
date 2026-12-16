package com.mannschaft.app.role.service;

import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.role.security.BillingPermissionGroupGuard;
import com.mannschaft.app.role.entity.PermissionEntity;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.PermissionGroupPermissionRepository;
import com.mannschaft.app.role.repository.PermissionRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.role.RoleErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.role.dto.PermissionGroupRequest;
import com.mannschaft.app.role.dto.PermissionGroupResponse;
import com.mannschaft.app.role.dto.UserPermissionGroupAssignRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 権限グループサービス。DEPUTY_ADMINへの権限委譲グループの管理を提供する。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class PermissionGroupService {

    private final PermissionGroupRepository permissionGroupRepository;
    private final PermissionGroupPermissionRepository permissionGroupPermissionRepository;
    private final PermissionRepository permissionRepository;
    private final UserPermissionGroupRepository userPermissionGroupRepository;
    private final AccessControlService accessControlService;
    private final RolePermissionCacheGenerationService cacheGenerationService;
    private final UserRowLockService userRowLockService;
    private final BillingPermissionGroupGuard billingPermissionGroupGuard;

    /**
     * 権限グループを作成する。
     */
    @Transactional
    public ApiResponse<PermissionGroupResponse> createPermissionGroup(Long scopeId, String scopeType,
                                                                       PermissionGroupRequest req, Long createdBy) {
        userRowLockService.lock(createdBy);
        boolean billingProtected = billingPermissionGroupGuard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.CREATE,
                createdBy, scopeId, scopeType, null, List.of(), req.getPermissionIds());
        // CMP-261211-1354: 当該スコープの ADMIN だけが権限グループを作成できる（権限名を問わない）。
        requireMutationAuthority(createdBy, scopeId, scopeType);

        // パーミッション存在確認
        validatePermissionIds(req.getPermissionIds(), req.getTargetRole());

        var builder = PermissionGroupEntity.builder()
                .name(req.getName())
                .targetRole(EnumInputParser.parse(PermissionGroupEntity.TargetRole.class, req.getTargetRole(), "targetRole"))
                .createdBy(createdBy);
        if ("TEAM".equals(scopeType)) {
            builder.teamId(scopeId);
        } else {
            builder.organizationId(scopeId);
        }
        PermissionGroupEntity group = builder.build();
        permissionGroupRepository.save(group);

        // パーミッション紐付け
        savePermissionGroupPermissions(group.getId(), req.getPermissionIds());
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.CREATE,
                    createdBy, null, scopeId, scopeType, group.getId(),
                    List.of(), req.getPermissionIds());
        }

        log.info("権限グループ作成完了: groupId={}, scopeType={}, scopeId={}", group.getId(), scopeType, scopeId);
        return ApiResponse.of(toResponse(group));
    }

    /**
     * 権限グループを更新する。
     */
    @Transactional
    public ApiResponse<PermissionGroupResponse> updatePermissionGroup(Long groupId, PermissionGroupRequest req,
                                                                       Long actorUserId) {
        userRowLockService.lock(actorUserId);
        PermissionGroupEntity group = permissionGroupRepository.findByIdForUpdate(groupId)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_006));

        // 束1 BOLA 根治: グループが属するスコープの ADMIN/DEPUTY_ADMIN でなければ、他テナントの実在 ID も不在と同一の
        // ROLE_006（404）へ畳む（存在オラクルの封鎖）。DEPUTY_ADMIN は一覧を読めるため存在を隠さず、下で 403 にする。
        // 課金権限ガード等より先に行う。
        concealUnlessScopeAdmin(actorUserId, group);
        List<Long> oldPermissionIds = permissionIdsForGroup(groupId);
        Long scopeId = scopeId(group);
        String scopeType = scopeType(group);
        boolean billingProtected = billingPermissionGroupGuard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.UPDATE,
                actorUserId, scopeId, scopeType, groupId,
                oldPermissionIds, req.getPermissionIds());
        // CMP-261211-1354: 更新（権限の追加・剥奪・targetRole 変更・改名）はグループの所属スコープの ADMIN だけ。
        requireMutationAuthority(actorUserId, group);

        // パーミッション存在確認
        validatePermissionIds(req.getPermissionIds(), req.getTargetRole());

        // 既存のグループを更新（toBuilderで新オブジェクト作成）
        PermissionGroupEntity updated = group.toBuilder()
                .name(req.getName())
                .targetRole(EnumInputParser.parse(PermissionGroupEntity.TargetRole.class, req.getTargetRole(), "targetRole"))
                .build();
        permissionGroupRepository.save(updated);

        // パーミッション紐付けを差し替え
        permissionGroupPermissionRepository.deleteByGroupId(groupId);
        // IDENTITY の INSERT が先行して uq_pgp に衝突しないよう、同一TX内で既存行の DELETE を先に反映する。
        permissionGroupPermissionRepository.flush();
        savePermissionGroupPermissions(groupId, req.getPermissionIds());
        cacheGenerationService.incrementGeneration(scopeType(group), scopeId(group));
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.UPDATE,
                    actorUserId, null, scopeId, scopeType, groupId,
                    oldPermissionIds, req.getPermissionIds());
        }

        log.info("権限グループ更新完了: groupId={}", groupId);
        return ApiResponse.of(toResponse(updated));
    }

    /**
     * 権限グループを複製する。
     */
    @Transactional
    public ApiResponse<PermissionGroupResponse> duplicatePermissionGroup(Long groupId, Long createdBy) {
        userRowLockService.lock(createdBy);
        PermissionGroupEntity original = permissionGroupRepository.findByIdForUpdate(groupId)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_006));

        // 他テナントの実在 ID は不在と同一の ROLE_006（404）へ畳む（存在オラクルの封鎖）。課金権限ガード等より先に行う。
        concealUnlessScopeAdmin(createdBy, original);
        List<Long> permissionIds = permissionIdsForGroup(groupId);
        Long scopeId = scopeId(original);
        String scopeType = scopeType(original);
        boolean billingProtected = billingPermissionGroupGuard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.DUPLICATE,
                createdBy, scopeId, scopeType, groupId, permissionIds, List.of());

        // CMP-261211-1354: 複製は複製元が属するスコープの ADMIN だけ。
        requireMutationAuthority(createdBy, original);

        // 複製エンティティ作成
        var dupBuilder = PermissionGroupEntity.builder()
                .name(original.getName() + " (コピー)")
                .targetRole(original.getTargetRole())
                .teamId(original.getTeamId())
                .organizationId(original.getOrganizationId())
                .createdBy(createdBy);
        PermissionGroupEntity copy = dupBuilder.build();
        permissionGroupRepository.save(copy);

        // パーミッション紐付けを複製
        savePermissionGroupPermissions(copy.getId(), permissionIds);
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.DUPLICATE,
                    createdBy, null, scopeId, scopeType, copy.getId(),
                    permissionIds, permissionIds);
        }

        log.info("権限グループ複製完了: originalId={}, newId={}", groupId, copy.getId());
        return ApiResponse.of(toResponse(copy));
    }

    /**
     * 権限グループを論理削除する。
     */
    @Transactional
    public void deletePermissionGroup(Long groupId, Long actorUserId) {
        userRowLockService.lock(actorUserId);
        PermissionGroupEntity group = permissionGroupRepository.findByIdForUpdate(groupId)
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_006));

        // 束1 BOLA 根治: グループが属するスコープの ADMIN/DEPUTY_ADMIN でなければ不在と同一の ROLE_006（404）へ畳む
        // （存在オラクルの封鎖）。課金権限ガード等より先に行う。削除そのものは下で ADMIN だけに許す（CMP-261211-1354）。
        concealUnlessScopeAdmin(actorUserId, group);
        List<Long> permissionIds = permissionGroupPermissionRepository.findByGroupId(groupId).stream()
                .map(PermissionGroupPermissionEntity::getPermissionId).toList();
        Long scopeId = scopeId(group);
        String scopeType = scopeType(group);
        boolean billingProtected = billingPermissionGroupGuard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.DELETE,
                actorUserId, scopeId, scopeType, groupId, permissionIds, List.of());
        requireMutationAuthority(actorUserId, group);
        userPermissionGroupRepository.deleteByGroupId(groupId);
        permissionGroupPermissionRepository.deleteByGroupId(groupId);
        permissionGroupRepository.delete(group);
        cacheGenerationService.incrementGeneration(scopeType(group), scopeId(group));
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.DELETE,
                    actorUserId, null, scopeId, scopeType, groupId,
                    permissionIds, List.of());
        }
        log.info("権限グループ削除完了: groupId={}", groupId);
    }

    /**
     * スコープ内の権限グループ一覧を取得する。
     */
    public List<PermissionGroupResponse> getPermissionGroups(Long scopeId, String scopeType) {
        return toResponses(findByScope(scopeId, scopeType));
    }

    /**
     * メンバー一覧に載せる、ユーザーごとの割当済み権限グループを一括で取得する（管理者向けの permission_groups）。
     *
     * <p>スコープ内のグループ一覧とユーザー割当をそれぞれ 1 クエリで取得し、スコープ外（他チーム・他組織）の
     * グループへの割当は混ぜない。割当が無いユーザーはキー自体が無い。</p>
     *
     * @param scopeId   チームまたは組織の ID
     * @param scopeType {@code TEAM} / {@code ORGANIZATION}
     * @param userIds   対象ユーザー ID
     * @return ユーザー ID → 割当済みグループ（グループ ID 昇順）
     */
    public Map<Long, List<MemberResponse.PermissionGroupRef>> findAssignedGroupsByUser(
            Long scopeId, String scopeType, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> scopeGroupNames = new HashMap<>();
        for (PermissionGroupEntity group : findByScope(scopeId, scopeType)) {
            scopeGroupNames.put(group.getId(), group.getName());
        }
        if (scopeGroupNames.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<MemberResponse.PermissionGroupRef>> result = new HashMap<>();
        userPermissionGroupRepository.findByUserIdIn(userIds).stream()
                .filter(row -> scopeGroupNames.containsKey(row.getGroupId()))
                .sorted(java.util.Comparator.comparing(UserPermissionGroupEntity::getGroupId))
                .forEach(row -> result.computeIfAbsent(row.getUserId(), k -> new ArrayList<>())
                        .add(new MemberResponse.PermissionGroupRef(row.getGroupId(), scopeGroupNames.get(row.getGroupId()))));
        return result;
    }

    /**
     * ユーザーが指定スコープ内で特定のパーミッションを保有しているかを判定する。
     *
     * <p>F09.13 Phase 2-α-3: DEPUTY_ADMIN の MANAGE/VIEW 区別など、
     * 権限グループ経由で個別ユーザーに割り当てられたパーミッションの有無を照会する。</p>
     *
     * <p><strong>判定アルゴリズム</strong>:</p>
     * <ol>
     *   <li>当該 scope（TEAM/ORGANIZATION）の {@link PermissionGroupEntity} を全件取得</li>
     *   <li>そのうちユーザーに割当られている group のみに絞り込み（{@code user_permission_groups}）</li>
     *   <li>それら group に紐付く {@code permission_group_permissions} を辿り、{@code permissionName} と一致する {@link PermissionEntity} が含まれるかを判定</li>
     * </ol>
     *
     * <p>ロール直付けの permission（{@code role_permissions} の {@code is_default=1} 等）は
     * 本メソッドでは判定しない。本メソッドは「権限グループ経由の明示付与」のみを対象とする。
     * SystemAdmin / ADMIN への自動付与判定は呼び出し側（例: {@code PropertyWorkPackageMaskingService}）で
     * ロールベースに別途行うこと。</p>
     *
     * @param userId         ユーザーID（null の場合は false）
     * @param scopeType      スコープ種別（"TEAM" / "ORGANIZATION"）
     * @param scopeId        スコープID
     * @param permissionName パーミッション名（例: "PROPERTY_HISTORY_MANAGE"）
     * @return 当該スコープ内で当該パーミッションを保有していれば true
     */
    public boolean hasPermission(Long userId, String scopeType, Long scopeId, String permissionName) {
        if (userId == null || scopeType == null || scopeId == null || permissionName == null) {
            return false;
        }
        if (!accessControlService.isMember(userId, scopeId, scopeType)) {
            return false;
        }
        String effectiveRoleName = accessControlService.resolveEffectiveRoleName(userId, scopeId, scopeType);
        if (effectiveRoleName == null) {
            return false;
        }
        // 1. 当該 scope の権限グループを取得
        List<PermissionGroupEntity> scopeGroups = findByScope(scopeId, scopeType);
        if (scopeGroups.isEmpty()) {
            return false;
        }
        List<Long> scopeGroupIds = scopeGroups.stream().map(PermissionGroupEntity::getId).toList();

        // 2. ユーザーに割当られている group のみに絞り込み
        List<UserPermissionGroupEntity> userAssignments = userPermissionGroupRepository.findByUserId(userId);
        List<Long> userGroupIds = userAssignments.stream()
                .map(UserPermissionGroupEntity::getGroupId)
                .filter(scopeGroupIds::contains)
                .toList();
        if (userGroupIds.isEmpty()) {
            return false;
        }

        // 3. それら group に紐付く permission を辿り、permissionName と一致するか判定
        for (Long groupId : userGroupIds) {
            PermissionGroupEntity group = scopeGroups.stream()
                    .filter(candidate -> candidate.getId().equals(groupId)).findFirst().orElse(null);
            if (group == null || group.getTargetRole() == null
                    || !effectiveRoleName.equals(group.getTargetRole().name())) {
                continue;
            }
            List<PermissionGroupPermissionEntity> pgps = permissionGroupPermissionRepository.findByGroupId(groupId);
            for (PermissionGroupPermissionEntity pgp : pgps) {
                PermissionEntity perm = permissionRepository.findById(pgp.getPermissionId()).orElse(null);
                if (perm != null && permissionName.equals(perm.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * ユーザーに権限グループを割り当てる。
     *
     * <p>Issue #2797 BOLA 根治: 付与対象の group は<b>引数のスコープに属するものに限る</b>。
     * 従来は {@code findById} による存在確認しかしておらず、別スコープの権限グループ ID を
     * 指定すると割当行が作られていた。削除側は既に {@link #findByScope} でスコープを絞っており、
     * 付与側だけが非対称に緩かった。判定を二重に書かず、削除側と<b>同じ集合</b>
     * （{@code scopeGroupIds}）を許可リストとして使う。</p>
     *
     * <p>スコープ外の ID は「見つからない」（{@link RoleErrorCode#ROLE_006} / 404）として扱う。
     * 存在しない ID と他スコープの ID を同一応答へ畳むことで、他組織にどの権限グループが
     * 存在するかを応答差から推し量れないようにする（{@link RoleErrorCode#ROLE_002} と同じ存在秘匿の作法）。</p>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void assignUserPermissionGroups(Long userId, Long scopeId, String scopeType,
                                           UserPermissionGroupAssignRequest req, Long assignedBy) {
        // CMP-048: 同一 ID は入力順を保って正規化し、割当行・監査情報を重複させない。
        List<Long> groupIds = req.getGroupIds().stream().distinct().toList();
        // 対象userの存在・所属を参照する前にactorのscope管理権限を確認し、情報漏えいを防ぐ。
        Map<Long, UserRowLockService.UserState> lockedUsers = userRowLockService.lockAll(assignedBy, userId);
        // CMP-261211-1354: 割当（追加・外し・差し替え）は当該スコープの ADMIN だけ（権限名を問わない。
        // DEPUTY_ADMIN の自己割当・他人への割当・委譲済み DEPUTY_ADMIN の再委譲を封じる）。
        try {
            requireMutationAuthority(assignedBy, scopeId, scopeType);
        } catch (BusinessException denied) {
            // F20.1 §2: 課金権限グループの割当は拒否も監査する。この拒否は課金ガードより前で起きるため、ここで記録してから
            // 同じ 403 を投げ直す。要求された groupIds だけで判定し、対象の既存割当は読まない（全解除の要求＝空配列は
            // 対象の旧割当を読まないと課金を含むか分からないが、認可前に対象の状態を読むと記録内容が対象の存在・
            // 所属で変わるため読まない）。応答は対象の状態によらず同じ。
            billingPermissionGroupGuard.recordAssignmentDenied(
                    assignedBy, userId, scopeId, scopeType, List.of(), groupIds);
            throw denied;
        }

        // 既存の割当を削除
        UserRowLockService.UserState userState = lockedUsers
                .getOrDefault(userId, UserRowLockService.UserState.ABSENT);
        if (userState == UserRowLockService.UserState.ABSENT) {
            if (groupIds.isEmpty()) {
                return;
            }
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        if (userState == UserRowLockService.UserState.INELIGIBLE_EXISTING
                && !groupIds.isEmpty()) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        List<PermissionGroupEntity> scopeGroups = findByScope(scopeId, scopeType);
        List<Long> scopeGroupIds = scopeGroups.stream()
                .map(PermissionGroupEntity::getId).toList();
        List<Long> currentScopeGroupIds = userPermissionGroupRepository.findByUserId(userId).stream()
                .map(UserPermissionGroupEntity::getGroupId)
                .filter(scopeGroupIds::contains)
                .toList();
        List<Long> requestedScopeGroupIds = groupIds.stream()
                .filter(scopeGroupIds::contains)
                .toList();
        List<Long> lockGroupIds = union(currentScopeGroupIds, requestedScopeGroupIds).stream()
                .sorted().toList();
        List<PermissionGroupEntity> lockedGroups = lockGroupIds.isEmpty()
                ? List.of() : permissionGroupRepository.findByIdInForUpdateOrderByIdAsc(lockGroupIds);
        if (!groupIds.isEmpty()) {
            if (groupIds.stream().anyMatch(id -> !scopeGroupIds.contains(id))) {
                throw new BusinessException(RoleErrorCode.ROLE_006);
            }
            validateAssignmentTarget(userId, scopeId, scopeType, groupIds, lockedGroups);
        }
        List<Long> oldGroupIds = userPermissionGroupRepository.findByUserId(userId).stream()
                .map(UserPermissionGroupEntity::getGroupId).filter(scopeGroupIds::contains).toList();
        List<Long> oldPermissionIds = oldGroupIds.stream().flatMap(id -> permissionIdsForGroup(id).stream()).toList();
        List<Long> newPermissionIds = groupIds.stream().filter(scopeGroupIds::contains)
                .flatMap(id -> permissionIdsForGroup(id).stream()).toList();
        if (lockedGroups.size() < lockGroupIds.size()
                && groupIds.stream().anyMatch(id -> lockedGroups.stream()
                .noneMatch(group -> group.getId().equals(id)))) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        boolean billingProtected = billingPermissionGroupGuard.authorizeAssignment(
                assignedBy, userId, scopeId, scopeType, oldGroupIds, groupIds);
        if (!scopeGroupIds.isEmpty()) {
            userPermissionGroupRepository.deleteByUserIdAndGroupIdIn(userId, scopeGroupIds);
        }

        // 新しい割当を作成
        for (Long groupId : groupIds) {
            // Issue #2797: 当該スコープに属する group のみ許可（越境付与の遮断）。
            if (!scopeGroupIds.contains(groupId)) {
                throw new BusinessException(RoleErrorCode.ROLE_006);
            }

            UserPermissionGroupEntity entity = UserPermissionGroupEntity.builder()
                    .userId(userId)
                    .groupId(groupId)
                    .assignedBy(assignedBy)
                    .build();
            userPermissionGroupRepository.save(entity);
        }

        log.info("ユーザー権限グループ割当完了: userId={}, scopeType={}, scopeId={}, groupCount={}",
                userId, scopeType, scopeId, groupIds.size());
        cacheGenerationService.incrementGeneration(scopeType, scopeId);
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.ASSIGN,
                    assignedBy, userId, scopeId, scopeType, null,
                    oldPermissionIds, newPermissionIds);
        }
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    /**
     * CMP-261211-1354（マスター裁定 2026-12-12）: 権限グループの作成・更新・複製・削除・割当は、TEAM・ORGANIZATION とも
     * 当該スコープの ADMIN だけに許す。DEPUTY_ADMIN は委譲の有無を問わず 403（{@code COMMON_002}）。
     *
     * <p>権限名による二分（ADMIN 専用権限の一覧に入れば ADMIN、それ以外は DEPUTY_ADMIN も可）は採らない。一覧に無い
     * MANAGE_SHIFTS・MANAGE_CHARTS 等を含むグループを DEPUTY_ADMIN が作って自分へ割り当て、権限を自己付与できたため。
     * 判定は {@code checkScopeAdminOnly}（スコープ ADMIN 本人で、かつ SYSTEM_ADMIN でない）。SYSTEM_ADMIN を理由に通す
     * 分岐は持たない（docs/security/03 §3.6）。{@code /me/permissions} の {@code canGrantAdminOnlyPermissions} が同じ判定
     * （{@code canActAsScopeAdminOnly}）を FE へ返す。</p>
     */
    private void requireMutationAuthority(Long actorUserId, Long scopeId, String scopeType) {
        accessControlService.checkScopeAdminOnly(actorUserId, scopeId, scopeType);
    }

    /**
     * グループの所属スコープの ADMIN/DEPUTY_ADMIN でなければ、不在 ID と同一の {@link RoleErrorCode#ROLE_006}（404）で拒否する
     * （存在オラクルの封鎖。docs/security/01 §3.3.2）。他テナントの実在 ID も一般メンバーも同じ応答にする。
     *
     * <p>{@code ScopeConcealingAccessGate} は使わない。(1) Gate の SYSTEM_ADMIN 素通しは docs/security/03 §3.6 に反する
     * （チームロールの無い SYSTEM_ADMIN も他の部外者と同じ 404 にする。shift の {@code ShiftManageAccessGate} と同方針）。
     * (2) Gate の「在籍者には 403」の作り分けは在籍判定（memberships）を要し、{@code @Transactional} のこのクラスから
     * membership ドメインの Repository へ届いて D-3T 番人に違反する。同スコープの一般メンバーにも 404 を返すことは、
     * マスター裁可（2026-12-02）による確定仕様である（docs/security/03 §3.7）。</p>
     */
    private void concealUnlessScopeAdmin(Long actorUserId, PermissionGroupEntity group) {
        if (!accessControlService.isAdminOrAbove(actorUserId, scopeId(group), scopeType(group))) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
    }

    private void requireMutationAuthority(Long actorUserId, PermissionGroupEntity group) {
        requireMutationAuthority(actorUserId, scopeId(group), scopeType(group));
    }

    private List<Long> permissionIdsForGroup(Long groupId) {
        return permissionGroupPermissionRepository.findByGroupId(groupId).stream()
                .map(PermissionGroupPermissionEntity::getPermissionId).toList();
    }

    private List<Long> union(List<Long> first, List<Long> second) {
        return java.util.stream.Stream.concat(first.stream(), second.stream()).distinct().toList();
    }

    private Long scopeId(PermissionGroupEntity group) {
        return group.getTeamId() != null ? group.getTeamId() : group.getOrganizationId();
    }

    private String scopeType(PermissionGroupEntity group) {
        return group.getTeamId() != null ? "TEAM" : "ORGANIZATION";
    }

    private void validateAssignmentTarget(Long userId, Long scopeId, String scopeType,
                                          List<Long> requestedGroupIds,
                                          List<PermissionGroupEntity> lockedGroups) {
        if (!accessControlService.isMember(userId, scopeId, scopeType)) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        String effectiveRole = accessControlService.resolveEffectiveRoleName(userId, scopeId, scopeType);
        if (effectiveRole == null) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        for (Long groupId : requestedGroupIds) {
            PermissionGroupEntity group = lockedGroups.stream()
                    .filter(candidate -> groupId.equals(candidate.getId()))
                    .findFirst()
                    .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_006));
            if (group.getTargetRole() == null || !effectiveRole.equals(group.getTargetRole().name())) {
                throw new BusinessException(RoleErrorCode.ROLE_006);
            }
        }
    }

    private void validatePermissionIds(List<Long> permissionIds, String targetRole) {
        List<PermissionEntity> found = permissionRepository.findByIdIn(permissionIds);
        if (found.size() != permissionIds.size()) {
            throw new BusinessException(RoleErrorCode.ROLE_007);
        }
        // 権限カタログ（GET /api/v1/permissions）と同じ判定: 権限グループに含められるのは TEAM/ORGANIZATION 分類の権限だけ。
        if (!found.stream().allMatch(p -> PermissionCatalogService.isGroupAssignable(p.getScope()))) {
            throw new BusinessException(RoleErrorCode.ROLE_007);
        }
        // 権限と対象ロールの組合せ制約（権限カタログの assignableTargetRoles と同じ定義）。例: 課金権限は DEPUTY_ADMIN 向けのみ。
        // 反する組合せは誰にも割り当てられないグループになるため 400 で拒否する。
        for (PermissionEntity permission : found) {
            if (!BillingPermissionGroupGuard.assignableTargetRoles(permission.getName()).contains(targetRole)) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
        }
    }

    private void savePermissionGroupPermissions(Long groupId, List<Long> permissionIds) {
        for (Long permId : permissionIds) {
            PermissionGroupPermissionEntity entity = PermissionGroupPermissionEntity.builder()
                    .groupId(groupId)
                    .permissionId(permId)
                    .build();
            permissionGroupPermissionRepository.save(entity);
        }
    }

    /**
     * スコープに応じてパーミッショングループを検索する。
     */
    private List<PermissionGroupEntity> findByScope(Long scopeId, String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return permissionGroupRepository.findByTeamId(scopeId);
        }
        return permissionGroupRepository.findByOrganizationId(scopeId);
    }

    private PermissionGroupResponse toResponse(PermissionGroupEntity group) {
        return toResponses(List.of(group)).get(0);
    }

    /**
     * グループごとに読まず、グループ→権限の対応と権限名をそれぞれ 1 クエリで解決する（一覧の N+1 回避。CMP-261211-1354）。
     * 権限の並びは permission_group_permissions の取得順（従来の 1 件ずつの解決と同じ）。
     */
    private List<PermissionGroupResponse> toResponses(List<PermissionGroupEntity> groups) {
        if (groups.isEmpty()) {
            return List.of();
        }
        Map<Long, List<Long>> permissionIdsByGroup = new HashMap<>();
        for (PermissionGroupPermissionEntity pgp : permissionGroupPermissionRepository
                .findByGroupIdIn(groups.stream().map(PermissionGroupEntity::getId).toList())) {
            permissionIdsByGroup.computeIfAbsent(pgp.getGroupId(), id -> new ArrayList<>()).add(pgp.getPermissionId());
        }
        List<Long> allPermissionIds = permissionIdsByGroup.values().stream().flatMap(List::stream).distinct().toList();
        Map<Long, String> namesById = new HashMap<>();
        if (!allPermissionIds.isEmpty()) {
            permissionRepository.findByIdIn(allPermissionIds).forEach(p -> namesById.put(p.getId(), p.getName()));
        }
        return groups.stream()
                .map(group -> new PermissionGroupResponse(
                        group.getId(), group.getName(), group.getTargetRole().name(),
                        permissionIdsByGroup.getOrDefault(group.getId(), List.of()).stream()
                                .map(namesById::get)
                                .filter(java.util.Objects::nonNull)
                                .toList(),
                        group.getCreatedAt()))
                .toList();
    }
}
