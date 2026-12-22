package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldResponse;
import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldsResponse;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractPriceReconcileService;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceHoldQueryRepository;
import com.mannschaft.app.billing.ContractKind;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 運営向けの保存済み表示と明示的な再照合を分ける。 */
@Service
@RequiredArgsConstructor
public class BillingPriceReconcileAdminService {
    private final BillingPriceHoldQueryRepository queries;
    private final BillingContractRepository contracts;
    private final BillingPriceBandVersionRepository bands;
    private final BillingContractPriceReconcileService reconcileService;

    @Transactional(readOnly = true)
    public BillingPriceReconcileHoldsResponse list(UUID contractId, int page, int size) {
        var pageable = PageRequests.of(page, size, 100);
        var found = queries.findHolds(contractId, pageable);
        var bandIds = found.getContent().stream().map(BillingContractEntity::getPriceBandVersionId)
                .filter(Objects::nonNull).distinct().toList();
        // 1ページ最大100件。価格帯は一括で読み、契約ごとの追加SELECTをしない。
        Map<UUID, BillingPriceBandVersionEntity> snapshots = bandIds.isEmpty() ? Map.of()
                : bands.findAllById(bandIds).stream().collect(Collectors.toMap(BillingPriceBandVersionEntity::getId, Function.identity()));
        var items = found.getContent().stream().map(contract -> response(contract,
                contract.getPriceBandVersionId() == null ? null : snapshots.get(contract.getPriceBandVersionId()),
                null, null, null)).toList();
        return BillingPriceReconcileHoldsResponse.builder().items(items).page(pageable.getPageNumber())
                .size(pageable.getPageSize()).total(found.getTotalElements()).build();
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public BillingPriceReconcileHoldResponse reconcile(UUID contractId) {
        var result = reconcileService.reconcile(contractId);
        var current = contracts.findByIdAndDeletedAtIsNull(contractId)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        var band = current.getPriceBandVersionId() == null ? null
                : bands.findByIdAndDeletedAtIsNull(current.getPriceBandVersionId()).orElse(null);
        boolean sameVersion = Objects.equals(current.getVersion(), result.version())
                && Objects.equals(current.getPriceReconcileCheckedAt(), result.checkedAt());
        String status = "UNVERIFIED";
        if (sameVersion && result.outcome() != BillingContractPriceReconcileService.Outcome.INDETERMINATE) {
            if (current.getPriceReconcileReason() != null) {
                status = "HELD";
            } else if (result.outcome() == BillingContractPriceReconcileService.Outcome.MATCHED) {
                status = "RECOVERED";
            }
        }
        // 観測後に別操作が進んだ場合、旧単価と新しい価格帯を対にして表示しない。
        String observed = sameVersion && result.outcome() != BillingContractPriceReconcileService.Outcome.INDETERMINATE
                && result.observedUnitAmount() != null
                ? result.observedUnitAmount().stripTrailingZeros().toPlainString() : null;
        String observedCurrency = observed != null ? result.observedCurrency() : null;
        return response(current, band, observed, observedCurrency, status);
    }

    private BillingPriceReconcileHoldResponse response(BillingContractEntity contract,
            BillingPriceBandVersionEntity band, String observed, String observedCurrency, String status) {
        return BillingPriceReconcileHoldResponse.builder().contractId(contract.getId())
                .productKind(contract.getContractKind().name())
                .productKey(contract.getContractKind() == ContractKind.PLAN ? contract.getPlanKey() : contract.getFeatureKey())
                .scopeKind(contract.getScopeKind().name()).scopeId(contract.getScopeId())
                .reason(contract.getPriceReconcileReason()).checkedAt(contract.getPriceReconcileCheckedAt())
                .expectedUnitAmount(band == null || band.getInputAmount() == null ? null : String.valueOf(band.getInputAmount()))
                .observedUnitAmount(observed).currency(band == null ? null : band.getCurrency())
                .observedCurrency(observedCurrency)
                .status(status).build();
    }
}
