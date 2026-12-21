package com.mannschaft.app.billing.campaign;

import java.time.Instant;
import java.util.List;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementScopeKind;

/** 割引キャンペーンの構造と受付期間の純粋な検証。商品が実在し有償かはカタログ側で確認する。 */
public final class DiscountCampaignRules {
    private DiscountCampaignRules() { }

    public enum Duration { FIRST_INVOICE, MONTHS }

    public record Product(BillingProductKind kind, String key) { }

    public static boolean validTargets(List<Product> products, List<EntitlementScopeKind> scopes) {
        return products != null && !products.isEmpty() && scopes != null && !scopes.isEmpty()
                && products.stream().allMatch(product -> product != null && product.kind() != null
                && product.key() != null && !product.key().isBlank())
                && scopes.stream().allMatch(scope -> scope != null);
    }

    public static boolean valid(Instant start, Instant end, int bps, Duration duration, Integer months) {
        return start != null && end != null && start.isBefore(end)
                && bps >= 1 && bps <= 10000
                && ((duration == Duration.FIRST_INVOICE && months == null)
                || (duration == Duration.MONTHS && months != null && months > 0));
    }

    public static boolean accepts(Instant start, Instant end, Instant now) {
        return start != null && end != null && now != null && start.isBefore(end)
                && !now.isBefore(start) && now.isBefore(end);
    }
}
