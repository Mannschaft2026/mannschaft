package com.mannschaft.app.team.api;

import com.mannschaft.app.team.service.ScopeAncestorResolver;
import com.mannschaft.app.visibility.api.ScopeKey;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** チームの親組織を一括解決する公開窓口。 */
@Service
@RequiredArgsConstructor
public final class ScopeAncestorResolverApi {
    private final ScopeAncestorResolver resolver;

    public Map<ScopeKey, Set<Long>> resolveParentOrgIds(Set<ScopeKey> scopes) {
        return resolver.resolveParentOrgIds(scopes);
    }
}
