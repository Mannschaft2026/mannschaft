package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;

/** 権利判定と、キャッシュされた許可を使える最終境界を計算する。 */
@Slf4j
@Service
@RequiredArgsConstructor
class EntitlementDecisionService {

    static final String CACHE_NAME = "entitlement:decision";

    private final FeatureCatalogRepository featureCatalogRepository;
    private final PlanFeatureRepository planFeatureRepository;
    private final EntitlementRepository entitlementRepository;
    private final ScopeClassificationService scopeClassificationService;
    @Qualifier("wallClock") private final Clock clock;

    @Cacheable(value = CACHE_NAME, key = "#scopeKind.name() + ':' + #scopeId + ':' + #featureKey")
    public Decision cached(EntitlementScopeKind scopeKind, Long scopeId, String featureKey) {
        return current(scopeKind, scopeId, featureKey);
    }

    Decision current(EntitlementScopeKind scopeKind, Long scopeId, String featureKey) {
        FeatureCatalogEntity feature = featureCatalogRepository.findById(featureKey).orElse(null);
        if (feature == null || !Boolean.TRUE.equals(feature.getEnabled())) {
            log.warn("isEntitled: unknown/disabled feature_key={} scope={}:{}", featureKey, scopeKind, scopeId);
            return new Decision(false, null);
        }
        if (planFeatureRepository.existsByPlanKeyAndFeatureKey(FeatureKeys.PLAN_FREE, featureKey)
                || (Boolean.TRUE.equals(feature.getFreeForNonprofit())
                    && scopeClassificationService.isNonProfitScope(scopeKind, scopeId))) {
            return new Decision(true, null);
        }
        var active = entitlementRepository.activeGrantWindow(scopeKind, scopeId, featureKey, LocalDateTime.now(clock));
        var latestEnd = active.getGrantCount() == active.getBoundedCount() ? active.getLatestEnd() : null;
        return new Decision(active.getGrantCount() > 0,
                latestEnd == null ? null : latestEnd.atZone(clock.getZone()).toInstant());
    }

    public record Decision(boolean allowed, Instant validUntil) { }
}
