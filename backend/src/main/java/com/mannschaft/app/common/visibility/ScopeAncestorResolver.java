package com.mannschaft.app.common.visibility;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.team.api.ScopeAncestorResolverApi;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 旧スコープキーを公開契約に変換する互換橋渡し。 */
@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
@TransitionalBridge(reason = "既存の親組織解決の呼び出し元との互換性を維持するため", removalLane = "L5")
public class ScopeAncestorResolver {
    private final ScopeAncestorResolverApi api;

    public Map<ScopeKey, Set<Long>> resolveParentOrgIds(Set<ScopeKey> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return Map.of();
        }
        Set<com.mannschaft.app.visibility.api.ScopeKey> converted = new HashSet<>();
        for (ScopeKey scope : scopes) {
            converted.add(new com.mannschaft.app.visibility.api.ScopeKey(scope.scopeType(), scope.scopeId()));
        }
        Map<ScopeKey, Set<Long>> result = new HashMap<>();
        api.resolveParentOrgIds(converted).forEach((key, value) ->
                result.put(new ScopeKey(key.scopeType(), key.scopeId()), value));
        return result;
    }
}
