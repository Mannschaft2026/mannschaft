package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 昇格commit後のACTIVE親・bandを一つの読取りtransactionで取得する。 */
@Service
@RequiredArgsConstructor
public class BillingPriceSnapshotReader {

    private final BillingPriceVersionRepository priceVersionRepository;
    private final BillingPriceBandVersionRepository priceBandVersionRepository;

    @Transactional(readOnly = true)
    public Optional<Candidate> readActive(
            BillingProductKind productKind,
            String productKey,
            EntitlementScopeKind scopeKind,
            Instant at) {
        List<BillingPriceVersionEntity> active = priceVersionRepository.findEffectiveCandidates(
                productKind,
                productKey,
                scopeKind,
                List.of(BillingPriceVersionStatus.ACTIVE),
                at);
        if (active.size() != 1) {
            return Optional.empty();
        }
        BillingPriceVersionEntity revision = active.getFirst();
        List<BillingPriceBandVersionEntity> bands = priceBandVersionRepository
                .findByPriceVersionIdAndDeletedAtIsNullOrderByBandNoAsc(revision.getId());
        if (bands.isEmpty() || bands.stream().anyMatch(band ->
                band.getStatus() != BillingPriceVersionStatus.ACTIVE || !isEffectiveAt(band, at))) {
            return Optional.empty();
        }
        return Optional.of(new Candidate(revision, List.copyOf(bands)));
    }

    /** 価格を昇格させず、指定時点に有効で全bandが揃う価格版を読む。 */
    @Transactional(readOnly = true)
    public Optional<Candidate> readEffective(
            BillingProductKind productKind,
            String productKey,
            EntitlementScopeKind scopeKind,
            Instant at) {
        List<BillingPriceVersionEntity> candidates = priceVersionRepository.findEffectiveCandidates(
                productKind, productKey, scopeKind,
                List.of(BillingPriceVersionStatus.ACTIVE, BillingPriceVersionStatus.SCHEDULED), at);
        if (candidates.size() != 1) {
            return Optional.empty();
        }
        BillingPriceVersionEntity revision = candidates.getFirst();
        List<BillingPriceBandVersionEntity> bands = priceBandVersionRepository
                .findByPriceVersionIdAndDeletedAtIsNullOrderByBandNoAsc(revision.getId());
        return bandsMatch(revision, bands)
                ? Optional.of(new Candidate(revision, List.copyOf(bands)))
                : Optional.empty();
    }

    private static boolean isEffectiveAt(BillingPriceBandVersionEntity band, Instant at) {
        return !band.getEffectiveFrom().isAfter(at)
                && (band.getEffectiveUntil() == null || at.isBefore(band.getEffectiveUntil()));
    }

    /** 価格版とその全bandの状態・適用範囲・有効期間が揃っているかを判定する。 */
    static boolean bandsMatch(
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

    public record Candidate(
            BillingPriceVersionEntity revision,
            List<BillingPriceBandVersionEntity> bands) {
    }
}
