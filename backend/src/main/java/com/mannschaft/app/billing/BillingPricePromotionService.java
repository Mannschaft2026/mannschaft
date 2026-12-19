package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 開始時刻を迎えた価格版を、公開参照に先立って原子的に昇格する。 */
@Service
@RequiredArgsConstructor
public class BillingPricePromotionService {

    private final BillingPriceVersionRepository priceVersionRepository;
    private final BillingPriceBandVersionRepository priceBandVersionRepository;

    @Transactional
    public boolean promoteDue(
            BillingProductKind productKind,
            String productKey,
            EntitlementScopeKind scopeKind,
            Instant now) {
        if (priceVersionRepository.countStartedScheduled(productKind, productKey, scopeKind, now) == 0L) {
            return false;
        }

        List<BillingPriceVersionEntity> revisions =
                priceVersionRepository.findAllForUpdate(productKind, productKey, scopeKind);
        List<BillingPriceVersionEntity> due = revisions.stream()
                .filter(revision -> revision.getStatus() == BillingPriceVersionStatus.SCHEDULED)
                .filter(revision -> !revision.getEffectiveFrom().isAfter(now))
                .toList();
        if (due.isEmpty()) {
            return false;
        }

        List<BillingPriceVersionEntity> effective = due.stream()
                .filter(revision -> isEffectiveAt(revision, now))
                .toList();
        List<BillingPriceVersionEntity> active = revisions.stream()
                .filter(revision -> revision.getStatus() == BillingPriceVersionStatus.ACTIVE)
                .toList();
        if (effective.size() > 1 || active.size() > 1) {
            return false;
        }

        List<PriceTransition> transitions = new ArrayList<>();
        for (BillingPriceVersionEntity revision : due) {
            List<BillingPriceBandVersionEntity> bands =
                    priceBandVersionRepository.findAllByPriceVersionIdForUpdate(revision.getId());
            if (!bandsMatch(revision, bands)) {
                return false;
            }
            // A→B→C の切替時刻を一度に過ぎた場合、Bは区間を保ったまま履歴へ進める。
            BillingPriceVersionStatus target = isEffectiveAt(revision, now)
                    ? BillingPriceVersionStatus.ACTIVE : BillingPriceVersionStatus.RETIRED;
            transitions.add(new PriceTransition(revision, bands, target));
        }

        if (!active.isEmpty()) {
            BillingPriceVersionEntity current = active.getFirst();
            if (!effective.isEmpty() || !isEffectiveAt(current, now)) {
                List<BillingPriceBandVersionEntity> bands =
                        priceBandVersionRepository.findAllByPriceVersionIdForUpdate(current.getId());
                if (!bandsMatch(current, bands)) {
                    return false;
                }
                transitions.add(new PriceTransition(current, bands, BillingPriceVersionStatus.RETIRED));
            }
        }

        transitions.forEach(transition -> {
            transition.revision().setStatus(transition.status());
            transition.bands().forEach(band -> band.setStatus(transition.status()));
        });
        return true;
    }

    private record PriceTransition(BillingPriceVersionEntity revision,
            List<BillingPriceBandVersionEntity> bands, BillingPriceVersionStatus status) {}

    private static boolean isEffectiveAt(BillingPriceVersionEntity revision, Instant at) {
        return !revision.getEffectiveFrom().isAfter(at)
                && (revision.getEffectiveUntil() == null || at.isBefore(revision.getEffectiveUntil()));
    }

    private static boolean bandsMatch(
            BillingPriceVersionEntity revision, List<BillingPriceBandVersionEntity> bands) {
        return !bands.isEmpty() && bands.stream().allMatch(band ->
                band.getStatus() == revision.getStatus()
                && revision.getId().equals(band.getPriceVersionId())
                && revision.getProductKind() == band.getProductKind()
                && revision.getProductKey().equals(band.getProductKey())
                && revision.getScopeKind() == band.getScopeKind()
                && Objects.equals(revision.getEffectiveFrom(), band.getEffectiveFrom())
                && Objects.equals(revision.getEffectiveUntil(), band.getEffectiveUntil()));
    }
}
