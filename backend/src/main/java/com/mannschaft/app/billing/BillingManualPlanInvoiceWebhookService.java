package com.mannschaft.app.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.api.BillingManualPlanSettlementEntry;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** Stripe から署名された独立請求書の入金事実だけを確定する。 */
@Service
public class BillingManualPlanInvoiceWebhookService {
    private final StripePaymentProvider provider;
    private final BillingContractOperationSagaService operations;
    private final BillingPlanCompensationStore store;
    private final BillingPlanPaidEvidence evidence;
    private final ObjectMapper json;
    @Autowired
    private BillingManualPlanSettlementEntry settlement;

    @Autowired
    public BillingManualPlanInvoiceWebhookService(StripePaymentProvider provider,
            BillingContractOperationSagaService operations, JdbcTemplate jdbc, ObjectMapper json) {
        this(provider, operations, new BillingPlanCompensationStore(jdbc), json);
    }

    BillingManualPlanInvoiceWebhookService(StripePaymentProvider provider, BillingContractOperationSagaService operations,
            BillingPlanCompensationStore store, ObjectMapper json) {
        this.provider = provider;
        this.operations = operations;
        this.store = store;
        this.json = json;
        this.evidence = new BillingPlanPaidEvidence(provider, BillingPlanPaidEvidence.stripeReader(provider), store, json);
    }

    public boolean handlePaidIfOwned(String payload, String signature) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        var event = provider.constructInvoiceEvent(payload, signature);
        if (event == null || !"invoice.paid".equals(event.type()) || !"manual".equals(event.billingReason())
                || event.subscriptionId() != null) return false;

        JsonNode node;
        try {
            node = json.readTree(payload).path("data").path("object");
        } catch (JsonProcessingException e) {
            throw new BusinessException(PaymentErrorCode.WEBHOOK_SIGNATURE_INVALID, e);
        }
        String rawOperation = node.path("metadata").path("billingOperationId").asText("");
        if (rawOperation.isBlank() || !node.path("metadata")
                .path(StripePaymentProvider.BILLING_MANUAL_INVOICE_SUBSCRIPTION_METADATA).isTextual()) return false;
        UUID operationId;
        try {
            operationId = UUID.fromString(rawOperation);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!operationId.toString().equals(rawOperation) || !operations.isManualPlanInvoice(operationId)) return false;
        String customer = node.path("customer").asText("");
        if (customer.isBlank() || event.invoiceId() == null || event.paymentIntentId() == null
                || store.findOwnedInvoice(event.invoiceId(), customer, event.paymentIntentId())
                        .filter(owned -> operationId.equals(owned.operationId())).isEmpty()) {
            throw new StripeWebhookRetryableException("独立した差額請求の予約を照合できません");
        }
        try {
            if (evidence.acceptVerified(event, node) == BillingPlanPaidEvidence.Result.REJECTED) {
                throw new StripeWebhookRetryableException("独立した差額請求の入金を照合できません");
            }
        } catch (BusinessException e) {
            throw new StripeWebhookRetryableException("独立した差額請求の入金を確認できません", e);
        }
        if (settlement != null) {
            try {
                if (settlement.reconcile(operationId, event.invoiceId(), event.paymentIntentId())
                        == BillingManualPlanInvoiceSettlementService.Result.AWAITING_RESULT) {
                    throw new StripeWebhookRetryableException("入金済みのプラン変更のStripe状態を確認中です");
                }
            } catch (StripeWebhookRetryableException retryable) {
                throw retryable;
            } catch (RuntimeException failure) {
                throw new StripeWebhookRetryableException("入金済みのプラン変更を反映できません", failure);
            }
        }
        return true;
    }
}
