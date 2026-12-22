package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * 初回の支払結果を照合した引継ぎに対する権利の書き込み。Stripe と契約状態は操作しない。
 *
 * <p>呼び出し側で引継ぎ、旧契約、新契約の順に行をロックし、旧契約が確認済みの期末で終了すること、
 * 対象の初回支払とその結果が一致することを確定してから呼ぶ。旧 Checkout 経路では使わない。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
class BillingPayerHandoverFirstPaymentGrants {

    private static final long GRACE_DAYS = 7;

    private final EntitlementRepository entitlementRepository;
    private final EntitlementIssuanceService issuanceService;
    private final Clock clock;

    /** 旧契約の終了予約を確かめた後、期末到達前に開始時刻付きの猶予を用意する。 */
    public List<String> prepareGrace(
            BillingContractEntity oldContract, BillingContractEntity newContract, Instant verifiedPeriodEnd) {
        LocalDateTime periodEnd = requireConsistentTransfer(oldContract, newContract, verifiedPeriodEnd);
        if (!clock.instant().isBefore(verifiedPeriodEnd)) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        return grantAt(oldContract, newContract, periodEnd, periodEnd,
                LocalDateTime.ofInstant(verifiedPeriodEnd.plus(GRACE_DAYS, ChronoUnit.DAYS), clock.getZone()));
    }

    /** 確定した初回不成立への付与。返り値は新規に付与した機能。再試行で付与期限は延長しない。 */
    public List<String> grantOnDecline(
            BillingContractEntity oldContract, BillingContractEntity newContract, Instant verifiedPeriodEnd) {
        LocalDateTime periodEnd = requireConsistentTransfer(oldContract, newContract, verifiedPeriodEnd);
        Instant graceEnd = verifiedPeriodEnd.plus(GRACE_DAYS, ChronoUnit.DAYS);
        Instant now = clock.instant();
        if (now.isBefore(verifiedPeriodEnd) || !now.isBefore(graceEnd)) {
            return List.of();
        }
        return grantAt(oldContract, newContract, periodEnd, periodEnd,
                LocalDateTime.ofInstant(graceEnd, clock.getZone()));
    }

    /** 課金成功の確認後、切替と同じトランザクションで通常の契約由来の権利を発行する。 */
    public List<String> grantOnSettlement(
            BillingContractEntity oldContract, BillingContractEntity newContract,
            Instant verifiedPeriodEnd, Instant submittedAt, Instant verifiedPaidAt) {
        LocalDateTime periodEnd = requireConsistentTransfer(oldContract, newContract, verifiedPeriodEnd);
        Instant now = clock.instant();
        if (submittedAt == null || submittedAt.isBefore(verifiedPeriodEnd)
                || !submittedAt.isBefore(verifiedPeriodEnd.plus(GRACE_DAYS, ChronoUnit.DAYS))
                || verifiedPaidAt.isBefore(submittedAt.truncatedTo(ChronoUnit.SECONDS))
                || verifiedPaidAt.isAfter(now)) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        LocalDateTime paidFrom = LocalDateTime.ofInstant(now, clock.getZone()).truncatedTo(ChronoUnit.MICROS);
        if (paidFrom.equals(periodEnd)) {
            // 猶予付与と同時刻でも、猶予行を通常付与で上書きせず、同じ一意キーも使わない。
            paidFrom = paidFrom.plus(1, ChronoUnit.MICROS);
        }
        return grantAt(oldContract, newContract, periodEnd, paidFrom, null);
    }

    private List<String> grantAt(BillingContractEntity oldContract, BillingContractEntity newContract,
                                 LocalDateTime periodEnd, LocalDateTime validFrom, LocalDateTime validUntil) {
        EntitlementSourceKind source = oldContract.getContractKind() == ContractKind.PLAN
                ? EntitlementSourceKind.PLAN : EntitlementSourceKind.ADDON;
        var issued = new HashSet<>(entitlementRepository.findFeatureKeysIssuedAt(source, newContract.getId(), validFrom));
        var keys = entitlementRepository.findFeatureKeysEffectiveImmediatelyBefore(source, oldContract.getId(), periodEnd)
                .stream()
                .filter(key -> !issued.contains(key))
                .toList();
        return issuanceService.issueAt(newContract.getScopeKind(), newContract.getScopeId(),
                newContract.getOrganizationId(), keys, source, newContract.getId(), validFrom, validUntil);
    }

    private LocalDateTime requireConsistentTransfer(
            BillingContractEntity oldContract, BillingContractEntity newContract, Instant verifiedPeriodEnd) {
        LocalDateTime periodEnd = LocalDateTime.ofInstant(verifiedPeriodEnd, clock.getZone());
        if (newContract.getStatus() != ContractStatus.PENDING_HANDOVER
                || Objects.equals(oldContract.getId(), newContract.getId())
                || (oldContract.getStatus() != ContractStatus.ACTIVE && oldContract.getStatus() != ContractStatus.EXPIRED)
                || !periodEnd.equals(oldContract.getCurrentPeriodEnd())
                || oldContract.getScopeKind() != newContract.getScopeKind()
                || !Objects.equals(oldContract.getScopeId(), newContract.getScopeId())
                || oldContract.getContractKind() != newContract.getContractKind()
                || !Objects.equals(oldContract.getPlanKey(), newContract.getPlanKey())
                || !Objects.equals(oldContract.getFeatureKey(), newContract.getFeatureKey())) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        return periodEnd;
    }
}
