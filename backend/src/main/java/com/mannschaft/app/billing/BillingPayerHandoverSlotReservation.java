package com.mannschaft.app.billing;

import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;

/** 旧契約の終了処理と同一スロットでの販売を、先行して保護する。 */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
class BillingPayerHandoverSlotReservation {

    private final ActiveContractPointerRepository pointers;
    private final Clock clock;

    /**
     * 引継ぎ、旧契約、新契約をロックした上で呼び出す。旧契約の利用権と期末はそのまま残す。
     * pointer を在籍中に新契約へ付け替えることで、旧Webhookの契約ID付き削除による穴を作らない。
     * 初回支払が未照合の間は、猶予が満了しても呼び出し側で占有を維持する。
     */
    public void reserve(BillingContractEntity oldContract, BillingContractEntity successor) {
        reserve(oldContract, successor, false);
    }

    /** Stripe で承認した期末どおりに終了したことを確認済みの場合だけ、失効処理後に予約を回収する。 */
    public void recoverAfterVerifiedEnd(BillingContractEntity oldContract, BillingContractEntity successor) {
        reserve(oldContract, successor, true);
    }

    private void reserve(BillingContractEntity oldContract, BillingContractEntity successor,
                         boolean verifiedEnded) {
        if (successor.getStatus() != ContractStatus.PENDING_HANDOVER
                || oldContract.getScopeKind() != successor.getScopeKind()
                || !Objects.equals(oldContract.getScopeId(), successor.getScopeId())
                || oldContract.getContractKind() != successor.getContractKind()
                || !Objects.equals(oldContract.getPlanKey(), successor.getPlanKey())
                || !Objects.equals(oldContract.getFeatureKey(), successor.getFeatureKey())
                || Objects.equals(oldContract.getId(), successor.getId())) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }

        String slot = oldContract.getContractKind() == ContractKind.ADDON ? oldContract.getFeatureKey() : "";
        var pointer = pointers.findBySlotForUpdate(
                oldContract.getScopeKind(), oldContract.getScopeId(), oldContract.getContractKind(), slot);
        if (pointer.filter(current -> successor.getId().equals(current.getContractId())).isPresent()) {
            return;
        }
        var now = LocalDateTime.now(clock);
        var periodEnd = oldContract.getCurrentPeriodEnd();
        boolean eligible = periodEnd != null && (verifiedEnded
                ? !now.isBefore(periodEnd) && (oldContract.getStatus() == ContractStatus.EXPIRED
                        || oldContract.getStatus() == ContractStatus.ACTIVE)
                : now.isBefore(periodEnd) && oldContract.getStatus() == ContractStatus.ACTIVE);
        if (!eligible || pointer.filter(current -> !oldContract.getId().equals(current.getContractId())).isPresent()
                || (pointer.isEmpty() && !verifiedEnded)) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        if (pointer.isPresent()) {
            pointer.get().setContractId(successor.getId());
            pointer.get().setOrganizationId(successor.getOrganizationId());
        } else {
            pointers.saveAndFlush(ActiveContractPointerEntity.builder()
                    .scopeKind(successor.getScopeKind()).scopeId(successor.getScopeId())
                    .contractKind(successor.getContractKind()).addonFeatureKey(slot)
                    .contractId(successor.getId()).organizationId(successor.getOrganizationId()).build());
        }
    }
}
