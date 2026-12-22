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
                        oldContract.getScopeKind(), oldContract.getScopeId(), oldContract.getContractKind(), slot)
                .orElseThrow(() -> new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE));
        if (successor.getId().equals(pointer.getContractId())) {
            return;
        }
        if (!oldContract.getId().equals(pointer.getContractId())
                || oldContract.getStatus() != ContractStatus.ACTIVE
                || oldContract.getCurrentPeriodEnd() == null
                || !LocalDateTime.now(clock).isBefore(oldContract.getCurrentPeriodEnd())) {
            throw new BusinessException(EntitlementErrorCode.HANDOVER_CONTRACT_NOT_ELIGIBLE);
        }
        pointer.setContractId(successor.getId());
        pointer.setOrganizationId(successor.getOrganizationId());
    }
}
