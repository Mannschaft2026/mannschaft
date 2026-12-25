package com.mannschaft.app.template.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.template.FeatureDisplayCatalog;
import com.mannschaft.app.template.FeatureDisplayScope;
import com.mannschaft.app.template.dto.FeatureDisplayPoliciesResponse;
import com.mannschaft.app.template.dto.FeatureDisplayPolicyItem;
import com.mannschaft.app.template.dto.UpdateFeatureDisplayPoliciesRequest;
import com.mannschaft.app.template.entity.ScopeFeatureDisplayPolicyEntity;
import com.mannschaft.app.template.repository.ScopeFeatureDisplayPolicyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 認可をTX外で行う段取り役。一般業務APIには表示設定を適用しない。 */
@Service
@RequiredArgsConstructor
public class ScopeFeatureDisplayPolicyService {
    private final AccessControlService accessControlService;
    private final ScopeFeatureDisplayPolicyRepository repository;
    private final ScopeFeatureDisplayPolicyWriter writer;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ExtendedScopeView extendedScopeView;

    public FeatureDisplayPoliciesResponse getSettings(Long actor, FeatureDisplayScope scope, Long scopeId) {
        checkReadAccess(actor, scope, scopeId);
        return visible(scope, response(scope, snapshot(repository.findByScopeTypeAndScopeId(scope, scopeId))));
    }

    public FeatureDisplayPoliciesResponse updateSettings(Long actor, FeatureDisplayScope scope, Long scopeId,
                                                         UpdateFeatureDisplayPoliciesRequest request) {
        // 空更新も認可を必須にし、SYSTEM_ADMIN以外は当該scopeのADMINだけに限定する。
        if (!accessControlService.isSystemAdmin(actor) && !accessControlService.isAdmin(actor, scopeId, scope.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        // 認可の後に表示版を照合し、次に閉鎖を判定する（SYSTEM_ADMIN にも効く）。拒否は全体で、1 件も保存しない。
        extendedScopeView.requireMatch();
        rejectClosedKeys(scope, request);
        validate(scope, request);
        return visible(scope, writer.applyUpdates(actor, scope, scopeId, request.features()));
    }

    /** 閉鎖中は範囲外キーを含む更新を拒否する。保存済みの値は消さない。 */
    private void rejectClosedKeys(FeatureDisplayScope scope, UpdateFeatureDisplayPoliciesRequest request) {
        if (request != null && request.features() != null && extendedScopeView.isClosed()
                && request.features().stream().anyMatch(item -> item != null && item.featureKey() != null
                        && FeatureDisplayCatalog.isExtendedScope(scope, item.featureKey()))) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

    /** 閉鎖中の応答から範囲外キーを除く。保存値はそのまま残るので、再開すれば元の値が見える。 */
    private FeatureDisplayPoliciesResponse visible(FeatureDisplayScope scope, FeatureDisplayPoliciesResponse response) {
        if (!extendedScopeView.isClosed()) {
            return response;
        }
        return new FeatureDisplayPoliciesResponse(response.features().stream()
                .filter(item -> !FeatureDisplayCatalog.isExtendedScope(scope, item.featureKey())).toList());
    }

    private void checkReadAccess(Long actor, FeatureDisplayScope scope, Long scopeId) {
        // CMP-261124-0159: 所属ロールの判定（ロールだけで通る経路を含む）に親チーム上限を AND する。非公開チームでは正式メンバー以上に
        // 限り、在籍サポーター・ゲスト・ロールだけ残った元管理者は部外者と同一の 403。公開側のチーム・組織では従来と同一。
        if (!accessControlService.isSystemAdmin(actor)
                && (!accessControlService.hasRoleOrAbove(actor, scopeId, scope.name(), "SUPPORTER")
                        || scopeContentAccessGate.isBeyondTeamContentCap(actor, scopeId, scope.name()))) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private static void validate(FeatureDisplayScope scope, UpdateFeatureDisplayPoliciesRequest request) {
        if (request == null || request.features() == null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        var keys = new HashSet<String>();
        for (FeatureDisplayPolicyItem item : request.features()) {
            if (item == null || item.featureKey() == null || item.memberVisible() == null || item.supporterVisible() == null
                    || !FeatureDisplayCatalog.keys(scope).contains(item.featureKey()) || !keys.add(item.featureKey())) {
                throw new BusinessException(CommonErrorCode.COMMON_001);
            }
        }
    }

    static Map<String, FeatureDisplayPolicyItem> snapshot(List<ScopeFeatureDisplayPolicyEntity> rows) {
        var result = new HashMap<String, FeatureDisplayPolicyItem>();
        for (var row : rows) {
            result.put(row.getFeatureKey(), new FeatureDisplayPolicyItem(row.getFeatureKey(), row.isMemberVisible(), row.isSupporterVisible()));
        }
        return result;
    }

    static FeatureDisplayPoliciesResponse response(FeatureDisplayScope scope, Map<String, FeatureDisplayPolicyItem> rows) {
        return new FeatureDisplayPoliciesResponse(FeatureDisplayCatalog.keys(scope).stream()
                .map(key -> rows.getOrDefault(key, new FeatureDisplayPolicyItem(key, true, true))).toList());
    }
}
