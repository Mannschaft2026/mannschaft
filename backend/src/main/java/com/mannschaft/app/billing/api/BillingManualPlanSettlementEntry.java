package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractChangeRepository;
import com.mannschaft.app.billing.BillingManualPlanInvoiceSettlementService;
import com.mannschaft.app.billing.BillingManualPlanInvoiceSettlementService.PaidInvoice;
import com.mannschaft.app.billing.BillingManualPlanInvoiceSettlementService.Result;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.PaidPlanSwitchTerms;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** 発行時に消費した承認の価格・期末の保存値から切替内容を再構成する。 */
@Service
@RequiredArgsConstructor
public class BillingManualPlanSettlementEntry {
    private final BillingPlanApprovalService approvals;
    private final BillingContractChangeRepository changes;
    private final BillingPriceBandVersionRepository prices;
    private final BillingManualPlanInvoiceSettlementService settlement;
    private final ObjectMapper json;

    public Result reconcile(UUID operationId, String invoiceRef, String intentRef) {
        var change = changes.findByOperationIdAndDeletedAtIsNull(operationId).orElseThrow(this::unavailable);
        var details = approvals.requireApprovedDetails(change.getId());
        if (details.periodStart() == null || details.nextAt() == null || details.members() == null || details.members() <= 0
                || !Objects.equals(change.getContractId(), details.contractId())
                || !Objects.equals(change.getFromPriceBandVersionId(), details.fromBand())
                || !Objects.equals(change.getToPriceBandVersionId(), details.toBand())
                || !Objects.equals(change.getStripeSubscriptionRef(), details.subscription())) throw unavailable();
        var oldPrice = prices.findByIdAndDeletedAtIsNull(details.fromBand())
                .map(price -> price.getStripePriceRef())
                .filter(ref -> !ref.isBlank()).orElseThrow(this::unavailable);
        var terms = new PaidPlanSwitchTerms(operationId.toString(), details.subscription(), details.stripeCustomer(),
                oldPrice, details.stripePrice(), details.members(), details.periodStart().getEpochSecond(),
                details.nextAt().getEpochSecond(), "billing-plan-switch:" + operationId);
        return settlement.reconcile(new PaidInvoice(operationId, invoiceRef, intentRef, snapshotHash(details)), terms);
    }

    String snapshotHash(BillingPlanApprovalService.Details details) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(details)));
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new StripeWebhookRetryableException("承認済みのプラン変更条件を照合できません", e);
        }
    }

    private StripeWebhookRetryableException unavailable() {
        return new StripeWebhookRetryableException("保存したプラン変更条件を確認できません");
    }
}
