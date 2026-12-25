package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingContractEntity;
import com.mannschaft.app.billing.BillingContractRepository;
import com.mannschaft.app.billing.invoice.BillingInvoiceOwner;
import com.mannschaft.app.billing.invoice.BillingInvoiceProjectionService;
import com.mannschaft.app.billing.invoice.BillingWebhookEventGate;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.EventEnvelope;
import com.mannschaft.app.billing.invoice.StripeBillingObjectView.InvoiceView;
import com.mannschaft.app.payment.service.StripeWebhookRetryableException;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 署名と Stripe 正本を確認した初回 invoice を保存済み試行・契約へ結び付ける。 */
@Service
@RequiredArgsConstructor
class BillingCheckoutInitialInvoiceTransactionService {
    private final BillingCheckoutAttemptRepository attempts;
    private final BillingContractRepository contracts;
    private final BillingCustomerJpaRepository customers;
    private final BillingWebhookEventGate eventGate;
    private final BillingInvoiceProjectionService projection;
    private final ObjectMapper mapper;
    private final BillingCheckoutActivationService activation;

    @Transactional
    boolean project(UUID attemptId, String metadataContractId, EventEnvelope envelope, String payload, InvoiceView invoice) {
        var attempt = attempts.findByIdForUpdate(attemptId).orElseThrow(
                () -> new StripeWebhookRetryableException("初回決済試行の予約を確認できません"));
        BillingContractEntity contract = contracts.findByIdAndDeletedAtIsNull(attempt.getContractId())
                .orElseThrow(() -> new StripeWebhookRetryableException("初回決済の契約を確認できません"));
        var customer = customers.findByPspCustomerRefAndDeletedAtIsNull(attempt.getStripeCustomerRef())
                .orElseThrow(() -> new StripeWebhookRetryableException("初回決済の Customer を確認できません"));
        UUID customerId = customer.getId();
        return eventGate.run(envelope, payload, invoice.id(), contract.getId(), customerId, () -> {
            try {
                JsonNode snapshot = mapper.readTree(attempt.getQuoteSnapshot());
                JsonNode initial = snapshot.path("initial");
                if (!initial.path("amountIncludingTax").isIntegralNumber()
                        || !initial.path("amountExcludingTax").isIntegralNumber()
                        || !initial.path("taxAmount").isIntegralNumber()
                        || attempt.getStripeLivemode() == null || attempt.getStripeLivemode() != envelope.livemode()
                        || !attempt.getContractId().toString().equals(metadataContractId)
                        || !Objects.equals(attempt.getStripeInitialInvoiceRef(), invoice.id())
                        || !Objects.equals(attempt.getStripeCustomerRef(), invoice.customerRef())
                        || !Objects.equals(contract.getBillingCustomerId(), customerId)
                        || !Objects.equals(contract.getScopeKind(), customer.getScopeKind())
                        || !Objects.equals(contract.getScopeId(), customer.getScopeId())
                        || !Objects.equals(contract.getPriceBandVersionId(), UUID.fromString(snapshot.path("priceBandVersionId").asText()))
                        || !"paid".equals(invoice.status()) || invoice.subscriptionRef() != null
                        || !"JPY".equalsIgnoreCase(invoice.currency()) || attempt.getInitialAmount() <= 0
                        || invoice.total() != initial.path("amountIncludingTax").asLong()
                        || invoice.discount() != 0 || !invoice.linesComplete() || invoice.lines().size() != 1) {
                    throw new StripeWebhookRetryableException("初回 invoice と承認・契約・税額の照合に失敗しました");
                }
                var line = invoice.lines().get(0);
                if (!line.taxInclusive() || line.amount() != invoice.total() || line.discountAmount() != 0
                        || line.taxAmount() != invoice.tax()
                        || !Objects.equals(line.taxName(), initial.path("taxName").asText())
                        || !Objects.equals(line.taxRateBasisPoints(), initial.path("taxRateBasisPoints").intValue())) {
                    throw new StripeWebhookRetryableException("初回 invoice の税明細が承認内容と一致しません");
                }
                projection.projectApprovedCheckoutPayment(invoice, new BillingInvoiceOwner(customerId, contract.getId(),
                        customer.getScopeKind(), customer.getScopeId(), customer.getOrganizationId()),
                        envelope.createdEpochSec());
                activation.activateIfReady(attempt);
            } catch (JsonProcessingException | IllegalArgumentException e) {
                throw new StripeWebhookRetryableException("初回 invoice の承認内容を復元できません", e);
            }
        });
    }
}
