package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * F20.1: 権利判定の単一実装（設計書 README §3.1 の判定式・02 §1.1）。
 *
 * <p>全ゲート（{@link EntitlementGuard}・結線先 3 箇所・後方互換ブリッジ）はこの 1 本を通る。
 * 判定式（正準）:</p>
 * <pre>
 * feature = featureCatalog.find(featureKey)
 * if feature == null || !feature.enabled: return false   // fail-safe（不明/無効キーは拒否＋WARN・AC-18）
 * if featureKey ∈ planFeatures(FREE): return true         // FREE 掲載機能（AC-05）
 * if feature.freeForNonprofit && isNonProfitScope: return true  // 非営利無料枠（機構・初期値は全 FALSE）
 * return exists active entitlement                        // 半開区間 [valid_from, valid_until)・revoked_at IS NULL
 * </pre>
 *
 * <p>キャッシュ済みの判定も、許可の有効期限に達したら DB で再判定する。</p>
 *
 * <p><b>時刻</b>: {@link Clock} を注入し（{@code utcClock} Bean）、テストで固定 Clock に差し替えて
 * 半開区間の境界（AC-06/08）を決定論的に検証できるようにする。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class EntitlementQueryService {

    private final FeatureCatalogRepository featureCatalogRepository;
    private final EntitlementDecisionService decisions;
    private final Clock clock;

    /** 権利判定の正準入口。キャッシュ TTL が権利の期限を延長してはならない。 */
    public boolean isEntitled(EntitlementScopeKind scopeKind, Long scopeId, String featureKey) {
        var decision = decisions.cached(scopeKind, scopeId, featureKey);
        LocalDateTime now = LocalDateTime.now(clock);
        if (decision.validUntil() != null && !now.isBefore(decision.validUntil())) {
            return decisions.current(scopeKind, scopeId, featureKey).allowed();
        }
        return decision.allowed();
    }

    /**
     * スコープが「利用できる機能」の feature_key 集合を返す（権利サマリ EP の {@code entitledFeatures} 合成・AC-23）。
     *
     * <p>個別判定と同じ権利判定を使う。一覧では従来どおりキャッシュを経由せず、DB の現在値を使う。</p>
     *
     * @return isEntitled=true となる feature_key 集合（sort_order 昇順・重複排除）
     */
    public Set<String> entitledFeatureKeys(EntitlementScopeKind scopeKind, Long scopeId) {
        List<FeatureCatalogEntity> enabledFeatures =
                featureCatalogRepository.findByEnabledTrueOrderBySortOrderAsc();
        Set<String> result = new LinkedHashSet<>();
        for (FeatureCatalogEntity feature : enabledFeatures) {
            String key = feature.getFeatureKey();
            // legacy.* は内部ブリッジ用途でカタログ表示から除外する（設計書 02 §2.1）。
            if (key.startsWith(FeatureKeys.CATALOG_HIDDEN_PREFIX)) {
                continue;
            }
            if (decisions.current(scopeKind, scopeId, key).allowed()) {
                result.add(key);
            }
        }
        return result;
    }
}
