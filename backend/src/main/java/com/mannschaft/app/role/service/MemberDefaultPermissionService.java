package com.mannschaft.app.role.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.role.PermissionExtendedScope;
import com.mannschaft.app.role.RoleErrorCode;
import com.mannschaft.app.role.dto.MemberPermissionSetting;
import com.mannschaft.app.role.dto.MemberPermissionUpdateItem;
import com.mannschaft.app.role.dto.MemberPermissionUpdateRequest;
import com.mannschaft.app.role.dto.MemberPermissionsResponse;
import com.mannschaft.app.role.entity.PermissionEntity;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.TeamRolePermissionEntity;
import com.mannschaft.app.role.repository.PermissionRepository;
import com.mannschaft.app.role.repository.RolePermissionRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.TeamRolePermissionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * チーム・組織ごとの MEMBER 既定権限を管理する。
 *
 * <p>範囲外機能の閉鎖中（陣 A4-7 T3a）は、範囲外の {@code MANAGE_FILES} を表示・保存の対象から外す。GET は 2 件、PUT は
 * {@code MANAGE_SCHEDULES}・{@code MANAGE_POSTS} の 2 件の完全指定で、{@code MANAGE_FILES} の保存値（行があってもなくても）は
 * 作らず・変えない。{@code MANAGE_FILES} を含む PUT は 403 {@code FEATURE_GATE_001}。開放中は従来どおり 3 件。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class MemberDefaultPermissionService {

    public static final List<String> DEFAULT_PERMISSION_NAMES = List.of(
            "MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS");

    private final RoleRepository roleRepository;
    private final RolePermissionRepository rolePermissionRepository;
    private final PermissionRepository permissionRepository;
    private final TeamRolePermissionRepository teamRolePermissionRepository;
    private final RolePermissionCacheGenerationService cacheGenerationService;
    private final AccessControlService accessControlService;
    private final ExtendedScopeView extendedScopeView;

    /** 指定スコープの MEMBER 既定3権限を返す。 */
    public MemberPermissionsResponse get(String scopeType, Long scopeId, Long actorUserId) {
        validateScope(scopeType, scopeId);
        // 認可を先に行う（権限なしが seed 欠落等の別エラーに化けず、常に 403 になるように）。
        accessControlService.checkScopeAdminOnly(actorUserId, scopeId, scopeType);
        RoleEntity memberRole = memberRole();
        return getAuthorized(scopeType, scopeId, memberRole);
    }

    private MemberPermissionsResponse getAuthorized(String scopeType, Long scopeId, RoleEntity memberRole) {
        Map<Long, Boolean> overrides = teamRolePermissionRepository
                .findByScopeTypeAndScopeIdAndRoleId(scopeType, scopeId, memberRole.getId())
                .stream().collect(Collectors.toMap(
                        TeamRolePermissionEntity::getPermissionId,
                        TeamRolePermissionEntity::getIsEnabled));
        List<PermissionEntity> permissions = defaultPermissions();
        Map<Long, Boolean> globalDefaults = memberCeilingDefaults(memberRole, permissions);
        boolean closed = extendedScopeView.isClosed();
        List<MemberPermissionSetting> settings = permissions.stream()
                .filter(permission -> !closed || !PermissionExtendedScope.isOutOfScope(permission.getName()))
                .map(permission -> {
                    boolean inherited = !overrides.containsKey(permission.getId());
                    boolean enabled = inherited
                            ? globalDefaults.getOrDefault(permission.getId(), false)
                            : overrides.get(permission.getId());
                    return new MemberPermissionSetting(permission.getName(), permission.getDisplayName(),
                            enabled, inherited);
                })
                .toList();
        return new MemberPermissionsResponse(scopeType, scopeId, "MEMBER", settings);
    }

    /**
     * 既定権限を完全指定で保存し、同一トランザクション内で認可キャッシュ世代を進める。
     *
     * <p>順序（陣立て書 §2-4）: スコープの検証（400）→ 認可（403）→ 構造（null・重複・未知は 400）→ 表示版の照合（409／400）
     * → 開閉ごとの集合（開放中は 3 件の完全一致。閉鎖中は {@code MANAGE_FILES} を含めば 403、2 件の完全一致でなければ 400）。</p>
     */
    @Transactional
    public MemberPermissionsResponse update(String scopeType, Long scopeId, Long actorUserId,
                                            MemberPermissionUpdateRequest request) {
        validateScope(scopeType, scopeId);
        accessControlService.checkScopeAdminOnly(actorUserId, scopeId, scopeType);
        RoleEntity memberRole = memberRole();
        Map<String, Boolean> requested = validateRequestStructure(request);
        extendedScopeView.requireMatch();
        boolean closed = extendedScopeView.isClosed();
        validateRequestedSet(requested.keySet(), closed);
        // 閉鎖中は範囲外（MANAGE_FILES）の行に触れない（既存の行も作り直さず、無ければ作らない。保持の原則 A）。
        List<PermissionEntity> permissions = defaultPermissions().stream()
                .filter(permission -> requested.containsKey(permission.getName()))
                .toList();
        memberCeilingDefaults(memberRole, permissions);
        Instant now = Instant.now();
        for (PermissionEntity permission : permissions) {
            var existing = teamRolePermissionRepository
                    .findByScopeTypeAndScopeIdAndRoleIdAndPermissionId(
                            scopeType, scopeId, memberRole.getId(), permission.getId());
            TeamRolePermissionEntity entity;
            if (existing.isPresent()) {
                entity = existing.get().toBuilder()
                        .isEnabled(requested.get(permission.getName()))
                        .updatedAt(now)
                        .build();
            } else {
                entity = TeamRolePermissionEntity.builder()
                        .scopeType(scopeType)
                        .scopeId(scopeId)
                        .roleId(memberRole.getId())
                        .permissionId(permission.getId())
                        .isEnabled(requested.get(permission.getName()))
                        .createdAt(now)
                        .updatedAt(now)
                        .build();
            }
            teamRolePermissionRepository.save(entity);
        }
        cacheGenerationService.incrementGeneration(scopeType, scopeId);
        return new MemberPermissionsResponse(scopeType, scopeId, "MEMBER", permissions.stream()
                .map(permission -> new MemberPermissionSetting(permission.getName(), permission.getDisplayName(),
                        requested.get(permission.getName()), false))
                .toList());
    }

    /** 構造の検証: null・重複・未知の名前、件数（2〜3）は 400。開閉に依らない。 */
    private Map<String, Boolean> validateRequestStructure(MemberPermissionUpdateRequest request) {
        if (request == null || request.permissions() == null
                || request.permissions().size() < 2 || request.permissions().size() > DEFAULT_PERMISSION_NAMES.size()) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        Map<String, Boolean> requested = new LinkedHashMap<>();
        for (MemberPermissionUpdateItem setting : request.permissions()) {
            if (setting == null || setting.name() == null || setting.enabled() == null
                    || !DEFAULT_PERMISSION_NAMES.contains(setting.name())
                    || requested.putIfAbsent(setting.name(), setting.enabled()) != null) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
        }
        return requested;
    }

    /**
     * 開閉ごとの集合の検証。開放中は 3 件の完全一致（欠落は 400）。閉鎖中は範囲外（{@code MANAGE_FILES}）を含めば
     * 403 {@code FEATURE_GATE_001}、範囲内 2 件の完全一致でなければ 400。
     */
    private void validateRequestedSet(Set<String> names, boolean closed) {
        if (!closed) {
            if (!names.equals(Set.copyOf(DEFAULT_PERMISSION_NAMES))) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
            return;
        }
        if (names.stream().anyMatch(PermissionExtendedScope::isOutOfScope)) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
        Set<String> inScope = DEFAULT_PERMISSION_NAMES.stream()
                .filter(name -> !PermissionExtendedScope.isOutOfScope(name))
                .collect(Collectors.toSet());
        if (!names.equals(inScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    private List<PermissionEntity> defaultPermissions() {
        Map<String, PermissionEntity> byName = permissionRepository.findByNameIn(DEFAULT_PERMISSION_NAMES)
                .stream().collect(Collectors.toMap(PermissionEntity::getName, Function.identity()));
        if (!byName.keySet().containsAll(DEFAULT_PERMISSION_NAMES)) {
            throw new BusinessException(RoleErrorCode.ROLE_007);
        }
        return DEFAULT_PERMISSION_NAMES.stream().map(byName::get).toList();
    }

    private RoleEntity memberRole() {
        return roleRepository.findByName("MEMBER")
                .orElseThrow(() -> new BusinessException(RoleErrorCode.ROLE_001));
    }

    private Map<Long, Boolean> memberCeilingDefaults(
            RoleEntity memberRole, List<PermissionEntity> permissions) {
        Map<Long, Boolean> defaults = rolePermissionRepository.findByRoleId(memberRole.getId())
                .stream().collect(Collectors.toMap(
                        rolePermission -> rolePermission.getPermissionId(),
                        rolePermission -> Boolean.TRUE.equals(rolePermission.getIsDefault())));
        boolean ceilingComplete = permissions.stream().allMatch(permission -> defaults.containsKey(permission.getId()));
        if (!ceilingComplete) {
            throw new IllegalStateException("MEMBER 既定3権限の role_permissions 天井が欠落しています");
        }
        return defaults;
    }

    private void validateScope(String scopeType, Long scopeId) {
        if (!("TEAM".equals(scopeType) || "ORGANIZATION".equals(scopeType))
                || scopeId == null || scopeId <= 0) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }
}
