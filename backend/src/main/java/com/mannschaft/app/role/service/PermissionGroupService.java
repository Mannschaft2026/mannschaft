package com.mannschaft.app.role.service;

import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.role.PermissionExtendedScope;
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
     * 範囲外機能の表示版（陣 A4-7 T3a）。閉鎖中は、範囲外の権限を<b>新しく選ぶ</b>操作を 403 {@code FEATURE_GATE_001} にし、
     * 保存済みの範囲外の紐付け・割当は消さない（{@link PermissionExtendedScope}）。照合（{@code requireMatch}）は
     * 認可の後・閉鎖の判定の前に行う。
     */
    private final ExtendedScopeView extendedScopeView;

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
        // A4-7: 表示版の照合 → 閉鎖中は範囲外 ID を含む作成を拒否する（原則 B）。
        extendedScopeView.requireMatch();
        if (extendedScopeView.isClosed() && containsOutOfScopePermission(req.getPermissionIds())) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }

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
        // A4-7（原則 A）: 閉鎖中は、保存済みの範囲外の紐付けを消さない。T3b＋T11 以降、閉鎖中の GET は範囲外の名前を返さず
        // （FE は範囲外の ID を送れない）、更新は表示版ヘッダが必須なので、閉鎖の版で一致した更新では
        // effective = 要求 ∪（既存 ∩ 範囲外）をサーバーが合成して保存する（409 にしない）。開放中・版の不一致（409）は合成しない。
        // 課金権限ガード・ADMIN 専用の判定は、既存の範囲外を含めた合成後の全権限で行う。
        // 要求そのものの重複は合成の前の要求で判定する（作成と同じ ROLE_007）。合成（union）は重複を取り除くため、
        // 後段の validatePermissionIds では検出できない。重複を取り除くのは、保存済みの範囲外と重なった分だけ。
        // 拒否は課金権限ガード・ADMIN 専用の判定の後に行う（403 COMMON_002 と拒否の監査を先に出す）。
        boolean duplicatedInRequest =
                req.getPermissionIds().stream().distinct().count() != req.getPermissionIds().size();
        boolean closed = extendedScopeView.isClosed();
        List<Long> retainedOutOfScope = closed ? outOfScopePermissionIds(oldPermissionIds) : List.of();
        List<Long> effectivePermissionIds = union(req.getPermissionIds(), retainedOutOfScope);
        boolean billingProtected = billingPermissionGroupGuard.authorizeMutation(
                BillingPermissionGroupGuard.Operation.UPDATE,
                actorUserId, scopeId, scopeType, groupId,
                oldPermissionIds, effectivePermissionIds);
        // CMP-261211-1354: 更新（権限の追加・剥奪・targetRole 変更・改名）はグループの所属スコープの ADMIN だけ。
        requireMutationAuthority(actorUserId, group);
        if (duplicatedInRequest) {
            throw new BusinessException(RoleErrorCode.ROLE_007);
        }
        extendedScopeView.requireMatch();
        if (closed) {
            // 原則 B: 既存に無い範囲外 ID の追加と、範囲外を含むグループの対象ロール変更を拒否する。
            List<Long> addedOutOfScope = outOfScopePermissionIds(req.getPermissionIds()).stream()
                    .filter(id -> !oldPermissionIds.contains(id)).toList();
            boolean roleChanged = !group.getTargetRole().name().equals(req.getTargetRole());
            if (!addedOutOfScope.isEmpty() || (roleChanged && !retainedOutOfScope.isEmpty())) {
                throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
            }
            // 保存済みの範囲外は要求に含まれていなくても合成で残す（閉鎖中の管理者には見えておらず、外す操作はできない。
            // 外すのは開放後に行う）。応答も範囲外の名前を出さないので、外せたと誤認させる表示にはならない。
        }

        // パーミッション存在確認
        validatePermissionIds(effectivePermissionIds, req.getTargetRole());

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
        savePermissionGroupPermissions(groupId, effectivePermissionIds);
        cacheGenerationService.incrementGeneration(scopeType(group), scopeId(group));
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.UPDATE,
                    actorUserId, null, scopeId, scopeType, groupId,
                    oldPermissionIds, effectivePermissionIds);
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
        // A4-7: 閉鎖中は範囲外を含むグループの複製を拒否する（原則 B。複製は新しい実効を生む）。
        extendedScopeView.requireMatch();
        if (extendedScopeView.isClosed() && containsOutOfScopePermission(permissionIds)) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }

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
                // 何も変えずに成功で終える場合も、表示版の照合は通す（単件解除で対象が不在のときと同じ順）。
                extendedScopeView.requireMatch();
                return;
            }
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        if (userState == UserRowLockService.UserState.INELIGIBLE_EXISTING
                && !groupIds.isEmpty()) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        // ID の射影で取る（Entity を先に載せると、後のロックのクエリが最新の対象ロールを反映しない）。
        List<Long> scopeGroupIds = scopeGroupIds(scopeId, scopeType);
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
        // 変更の前後と閉鎖の判定で共有する（ロック保持中に 1 回だけ問い合わせる）。
        Map<Long, List<Long>> permissionIdsByGroup = permissionIdsByGroup(
                union(oldGroupIds, groupIds.stream().filter(scopeGroupIds::contains).toList()));
        List<Long> oldPermissionIds = permissionIdsOf(permissionIdsByGroup, oldGroupIds);
        List<Long> newPermissionIds = permissionIdsOf(permissionIdsByGroup,
                groupIds.stream().filter(scopeGroupIds::contains).toList());
        if (lockedGroups.size() < lockGroupIds.size()
                && groupIds.stream().anyMatch(id -> lockedGroups.stream()
                .noneMatch(group -> group.getId().equals(id)))) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        boolean billingProtected = billingPermissionGroupGuard.authorizeAssignment(
                assignedBy, userId, scopeId, scopeType, oldPermissionIds, newPermissionIds);
        // A4-7: 閉鎖中は、新しく付けるグループに範囲外を含むものがあれば拒否する（原則 B）。
        // 既に付いているものを残す・外すのは可（原則 A。外した結果 MEMBER が既定権限に戻るのは例外として許容）。
        extendedScopeView.requireMatch();
        if (extendedScopeView.isClosed()) {
            List<Long> addedGroupIds = groupIds.stream().filter(id -> !oldGroupIds.contains(id)).toList();
            requireNoOutOfScopeGroup(permissionIdsOf(permissionIdsByGroup, addedGroupIds));
        }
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

    /**
     * ユーザーに権限グループを<b>1 件だけ追加</b>する（管理用の単件割当。陣 A4-7 T3a・AC-18）。
     *
     * <p>これまでの単件割当は全件置換（{@link #assignUserPermissionGroups}）に {@code List.of(id)} を渡していたため、
     * ほかの割当が消えていた。差分操作にし、変わる行だけを INSERT する（残す割当の {@code assignedBy}・{@code createdAt} は変わらない）。</p>
     * <ul>
     *   <li>差分を計算する前に、{@code groupId} が引数のスコープに実在することを検証する。他スコープ・不存在は 404 {@code ROLE_006}・DB 不変。</li>
     *   <li>割当済みなら、認可・対象の確認・表示版の照合を済ませた後に何もしない（200・重複行を作らない。使用者行のロックの中で存在を確認する）。
     *       新しい実効を生まないので、閉鎖中の範囲外を含むグループでも閉鎖の 403 にはしない。</li>
     *   <li>閉鎖中に範囲外を含むグループを新規に追加する場合は 403 {@code FEATURE_GATE_001}・DB 不変。</li>
     *   <li>使用者行・グループ行のロック、課金権限ガード（{@code requireMutationAuthority} はスコープ ADMIN 本人の判定として最初に行う。CMP-261211-1354）、
     *       キャッシュ世代の更新は、全件指定の割当と同じ順で行う。</li>
     * </ul>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void addUserPermissionGroup(Long groupId, Long userId, Long scopeId, String scopeType, Long assignedBy) {
        Map<Long, UserRowLockService.UserState> lockedUsers = userRowLockService.lockAll(assignedBy, userId);
        // CMP-261211-1354: 単件割当も当該スコープの ADMIN だけ（権限名を問わない）。対象やグループの存在を読む前に判定する。
        try {
            requireMutationAuthority(assignedBy, scopeId, scopeType);
        } catch (BusinessException denied) {
            // F20.1 §2: 課金権限グループの割当は拒否も監査する（指定グループだけで判定し、対象の状態は読まない）。
            billingPermissionGroupGuard.recordAssignmentDenied(
                    assignedBy, userId, scopeId, scopeType, List.of(), List.of(groupId));
            throw denied;
        }
        // ID の射影で取る（Entity を先に載せると、後のロックのクエリが最新の対象ロールを反映しない）。
        List<Long> scopeGroupIds = scopeGroupIds(scopeId, scopeType);
        if (!scopeGroupIds.contains(groupId)) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        UserRowLockService.UserState userState = lockedUsers
                .getOrDefault(userId, UserRowLockService.UserState.ABSENT);
        if (userState != UserRowLockService.UserState.ACTIVE) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        List<Long> oldGroupIds = currentScopeGroupIds(userId, scopeGroupIds);
        List<Long> newGroupIds = union(oldGroupIds, List.of(groupId));
        List<PermissionGroupEntity> lockedGroups = permissionGroupRepository
                .findByIdInForUpdateOrderByIdAsc(newGroupIds.stream().sorted().toList());
        validateAssignmentTarget(userId, scopeId, scopeType, List.of(groupId), lockedGroups);
        Map<Long, List<Long>> permissionIdsByGroup = permissionIdsByGroup(newGroupIds);
        List<Long> oldPermissionIds = permissionIdsOf(permissionIdsByGroup, oldGroupIds);
        List<Long> newPermissionIds = permissionIdsOf(permissionIdsByGroup, newGroupIds);
        boolean billingProtected = billingPermissionGroupGuard.authorizeAssignment(
                assignedBy, userId, scopeId, scopeType, oldPermissionIds, newPermissionIds);
        extendedScopeView.requireMatch();
        if (oldGroupIds.contains(groupId)) {
            // 割当済み: 新しい実効を生まないので何もしない（冪等）。
            return;
        }
        if (extendedScopeView.isClosed()) {
            requireNoOutOfScopeGroup(permissionIdsOf(permissionIdsByGroup, List.of(groupId)));
        }
        userPermissionGroupRepository.save(UserPermissionGroupEntity.builder()
                .userId(userId)
                .groupId(groupId)
                .assignedBy(assignedBy)
                .build());
        log.info("ユーザー権限グループ単件割当完了: userId={}, groupId={}, scopeType={}, scopeId={}",
                userId, groupId, scopeType, scopeId);
        cacheGenerationService.incrementGeneration(scopeType, scopeId);
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.ASSIGN,
                    assignedBy, userId, scopeId, scopeType, null,
                    oldPermissionIds, newPermissionIds);
        }
    }

    /**
     * ユーザーから権限グループを<b>1 件だけ外す</b>（管理用の単件解除。陣 A4-7 T3a・AC-18）。
     *
     * <p>これまでの単件解除はパスの {@code id} を使わず、全件置換に {@code List.of()} を渡して<b>全割当を消していた</b>。
     * 差分操作にし、指定したグループの行だけを DELETE する。</p>
     * <ul>
     *   <li>差分を計算する前に、{@code groupId} が引数のスコープに実在することを検証する。他スコープ・不存在は 404 {@code ROLE_006}・DB 不変。</li>
     *   <li>割り当てていないグループの解除は、認可・表示版の照合の後に何もしない（200・冪等）。</li>
     *   <li>閉鎖中でも解除は拒否しない（保持の原則 (A) は解除を妨げない。MEMBER が既定権限に戻るのは例外として許容）。</li>
     *   <li>対象ユーザーが不在なら何もしない（従来の全件置換に空を渡したときと同じ）。</li>
     * </ul>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void removeUserPermissionGroup(Long groupId, Long userId, Long scopeId, String scopeType, Long actorUserId) {
        Map<Long, UserRowLockService.UserState> lockedUsers = userRowLockService.lockAll(actorUserId, userId);
        // CMP-261211-1354: 単件解除も当該スコープの ADMIN だけ（権限名を問わない）。対象やグループの存在を読む前に判定する。
        try {
            requireMutationAuthority(actorUserId, scopeId, scopeType);
        } catch (BusinessException denied) {
            // F20.1 §2: 課金権限グループの解除は拒否も監査する（指定グループだけで判定し、対象の状態は読まない）。
            billingPermissionGroupGuard.recordAssignmentDenied(
                    actorUserId, userId, scopeId, scopeType, List.of(groupId), List.of());
            throw denied;
        }
        // ID の射影で取る（Entity を先に載せると、後のロックのクエリが最新の対象ロールを反映しない）。
        List<Long> scopeGroupIds = scopeGroupIds(scopeId, scopeType);
        if (!scopeGroupIds.contains(groupId)) {
            throw new BusinessException(RoleErrorCode.ROLE_006);
        }
        if (lockedUsers.getOrDefault(userId, UserRowLockService.UserState.ABSENT)
                == UserRowLockService.UserState.ABSENT) {
            extendedScopeView.requireMatch();
            return;
        }
        List<Long> oldGroupIds = currentScopeGroupIds(userId, scopeGroupIds);
        List<Long> newGroupIds = oldGroupIds.stream().filter(id -> !id.equals(groupId)).toList();
        List<Long> lockGroupIds = union(oldGroupIds, List.of(groupId)).stream().sorted().toList();
        permissionGroupRepository.findByIdInForUpdateOrderByIdAsc(lockGroupIds);
        Map<Long, List<Long>> permissionIdsByGroup = permissionIdsByGroup(oldGroupIds);
        List<Long> oldPermissionIds = permissionIdsOf(permissionIdsByGroup, oldGroupIds);
        List<Long> newPermissionIds = permissionIdsOf(permissionIdsByGroup, newGroupIds);
        boolean billingProtected = billingPermissionGroupGuard.authorizeAssignment(
                actorUserId, userId, scopeId, scopeType, oldPermissionIds, newPermissionIds);
        extendedScopeView.requireMatch();
        if (!oldGroupIds.contains(groupId)) {
            // 割り当てていない: 何もしない（冪等）。
            return;
        }
        userPermissionGroupRepository.deleteByUserIdAndGroupIdIn(userId, List.of(groupId));
        log.info("ユーザー権限グループ単件解除完了: userId={}, groupId={}, scopeType={}, scopeId={}",
                userId, groupId, scopeType, scopeId);
        cacheGenerationService.incrementGeneration(scopeType, scopeId);
        if (billingProtected) {
            billingPermissionGroupGuard.recordSuccess(
                    BillingPermissionGroupGuard.Operation.ASSIGN,
                    actorUserId, userId, scopeId, scopeType, null,
                    oldPermissionIds, newPermissionIds);
        }
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private List<Long> currentScopeGroupIds(Long userId, List<Long> scopeGroupIds) {
        return userPermissionGroupRepository.findByUserId(userId).stream()
                .map(UserPermissionGroupEntity::getGroupId)
                .filter(scopeGroupIds::contains)
                .distinct()
                .toList();
    }

    /** グループ ID ごとの権限 ID を 1 回の問い合わせでまとめて取る（ロック保持中の N+1 を避ける）。 */
    private Map<Long, List<Long>> permissionIdsByGroup(List<Long> groupIds) {
        if (groupIds.isEmpty()) {
            return Map.of();
        }
        return permissionGroupPermissionRepository.findByGroupIdIn(groupIds).stream()
                .collect(java.util.stream.Collectors.groupingBy(PermissionGroupPermissionEntity::getGroupId,
                        java.util.stream.Collectors.mapping(PermissionGroupPermissionEntity::getPermissionId,
                                java.util.stream.Collectors.toList())));
    }

    private List<Long> permissionIdsOf(Map<Long, List<Long>> permissionIdsByGroup, List<Long> groupIds) {
        return groupIds.stream()
                .flatMap(id -> permissionIdsByGroup.getOrDefault(id, List.of()).stream())
                .distinct()
                .toList();
    }

    /** 指定した権限 ID のうち、範囲外の権限（{@link PermissionExtendedScope}）の ID。未知の ID は含めない。 */
    private List<Long> outOfScopePermissionIds(List<Long> permissionIds) {
        if (permissionIds == null || permissionIds.isEmpty()) {
            return List.of();
        }
        return permissionRepository.findByIdIn(permissionIds).stream()
                .filter(p -> PermissionExtendedScope.isOutOfScope(p.getName()))
                .map(PermissionEntity::getId)
                .toList();
    }

    private boolean containsOutOfScopePermission(List<Long> permissionIds) {
        return !outOfScopePermissionIds(permissionIds).isEmpty();
    }

    /** 閉鎖中に、新しく付けるグループの権限（{@code addedPermissionIds}）に範囲外があれば 403 {@code FEATURE_GATE_001}。 */
    private void requireNoOutOfScopeGroup(List<Long> addedPermissionIds) {
        if (containsOutOfScopePermission(addedPermissionIds)) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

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
    /**
     * スコープの権限グループ ID（Entity を読み込まない射影）。割当系はこれで範囲を確かめてから、グループ行をロックして最新を読む。
     */
    private List<Long> scopeGroupIds(Long scopeId, String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return permissionGroupRepository.findIdsByTeamId(scopeId);
        }
        return permissionGroupRepository.findIdsByOrganizationId(scopeId);
    }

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
     *
     * <p>陣 A4-7 T3b（AC-8 (7)）: 閉鎖中は {@code permissions} から範囲外の名前を除く（{@link PermissionExtendedScope#isVisible}）。
     * {@code restrictedByExtendedScope} は隠した分を含む全権限で判定する。{@code retainedByExtendedScope} も名前を出さないため
     * 常に空にする。名前の絞り込みは更新ヘッダの必須化（T11）と同じ PR で有効にした（先に隠すと、ヘッダを送らない旧 FE が
     * 範囲外 ID を落として開放後に保存し、紐付けが消える）。閉鎖中かは一覧でも 1 回だけ評価する。</p>
     */
    private List<PermissionGroupResponse> toResponses(List<PermissionGroupEntity> groups) {
        if (groups.isEmpty()) {
            return List.of();
        }
        boolean closed = extendedScopeView.isClosed();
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
                .map(group -> {
                    List<String> permissions = permissionIdsByGroup.getOrDefault(group.getId(), List.of()).stream()
                            .map(namesById::get)
                            .filter(java.util.Objects::nonNull)
                            .toList();
                    boolean restricted = closed && PermissionExtendedScope.containsOutOfScope(permissions);
                    List<String> visible = permissions.stream()
                            .filter(name -> PermissionExtendedScope.isVisible(name, closed))
                            .toList();
                    return new PermissionGroupResponse(
                            group.getId(), group.getName(), group.getTargetRole().name(),
                            visible, group.getCreatedAt(), restricted, List.of());
                })
                .toList();
    }
}
