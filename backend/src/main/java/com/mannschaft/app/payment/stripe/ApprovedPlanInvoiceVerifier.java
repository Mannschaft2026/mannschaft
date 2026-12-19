package com.mannschaft.app.payment.stripe;

import java.util.List;
import java.util.Objects;

/** 支払前の判定。Stripe の確定済み invoice と全ページの明細を呼出側が取得する。 */
final class ApprovedPlanInvoiceVerifier {
    private ApprovedPlanInvoiceVerifier() { }
    record Line(String description, long gross, long net, long tax, String currency) { }
    record Terms(String operation, String contract, String customer, String subscription, String paymentMethod,
                 String currency, long gross, long net, long tax, List<Line> lines) {
        Terms { lines = lines == null ? null : List.copyOf(lines); }
    }
    record Finalized(String status, boolean completeLines, Terms terms) { }

    static boolean matches(Terms expected, Finalized observed) {
        if (expected == null || observed == null || !"open".equals(observed.status()) || !observed.completeLines()
                || observed.terms() == null || expected.lines() == null || expected.lines().isEmpty()
                || expected.gross() <= 0 || expected.currency() == null || expected.currency().isBlank()
                || expected.operation() == null || expected.operation().isBlank()
                || expected.contract() == null || expected.contract().isBlank()
                || expected.customer() == null || expected.customer().isBlank()
                || expected.subscription() == null || expected.subscription().isBlank()
                || expected.paymentMethod() == null || expected.paymentMethod().isBlank()) return false;
        return Objects.equals(expected, observed.terms());
    }
}
