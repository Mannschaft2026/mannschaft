package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.billing.BillingChangePreviewRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 署名付きの専用契約Webhookが、元の単回承認に結び付く見積りを照合するための読取境界。 */
@Service
@RequiredArgsConstructor
public class BillingPlanInvoiceApprovalEvidence {
    private final BillingPlanApprovalAttemptRepository attempts;
    private final BillingChangePreviewRepository previews;
    private final ObjectMapper mapper;

    public record ApprovedInvoice(long amount, String currency, List<InvoicePreviewLine> lines, int quantity) { }

    public Optional<ApprovedInvoice> find(UUID contractId, UUID changeId, Long actorId, UUID billingCustomerId,
                                          String customerRef, UUID fromBand, UUID toBand) {
        var attempt = attempts.findByChangeId(changeId)
                .filter(a -> Objects.equals(a.getContractId(), contractId)
                        && Objects.equals(a.getActorId(), actorId)
                        && Objects.equals(a.getBillingCustomerId(), billingCustomerId)
                        && Objects.equals(a.getStripeCustomerRef(), customerRef))
                .orElse(null);
        if (attempt == null) return Optional.empty();
        return previews.findByIdAndContractIdAndDeletedAtIsNull(attempt.getPreviewId(), contractId)
                .filter(p -> p.getConsumedAt() != null && p.getMemberCount() != null
                        && Objects.equals(p.getActorId(), actorId)
                        && Objects.equals(p.getBillingCustomerId(), billingCustomerId)
                        && Objects.equals(p.getFromPriceBandVersionId(), fromBand)
                        && Objects.equals(p.getToPriceBandVersionId(), toBand))
                .flatMap(p -> read(p.getAmountSnapshot(), p.getMemberCount()));
    }

    private Optional<ApprovedInvoice> read(String snapshot, int quantity) {
        try {
            var amount = mapper.readValue(snapshot, BillingPlanChangePreviewService.AmountSnapshot.class);
            if (amount.stripeAmountDueNow() < 0 || amount.currency() == null
                    || amount.currency().isBlank() || amount.lines() == null) {
                return Optional.empty();
            }
            return Optional.of(new ApprovedInvoice(amount.stripeAmountDueNow(), amount.currency(), amount.lines(), quantity));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
