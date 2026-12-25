package com.mannschaft.app.billing.invoice;

import com.mannschaft.app.billing.EntitlementScopeKind;

import java.util.UUID;

/**
 * F20.1 PR5: invoice 投影の所有者（scope-owned Customer と、紐づく契約）。
 *
 * <p>所有判定は {@code psp_subscription_ref} の DB ヒット<b>単独では行わない</b>。
 * {@code invoice.customer} が scope 所有の Stripe Customer、または対象契約の専用 Stripe Customer と
 * 一致することを併せて確かめる。専用顧客の履歴も対象スコープの論理 Customer ID を使う。</p>
 *
 * @param billingCustomerId scope 所有の {@code billing_customers.id}
 * @param contractId        紐づく {@code billing_contracts.id}（subscription 未紐付なら {@code null}）
 * @param scopeKind         scope 種別
 * @param scopeId           scope ID
 * @param organizationId    組織 ID（scope が ORG 以外なら {@code null} でよい）
 * @param source            対象契約の Stripe 顧客の種別と更新可能状態
 */
public record BillingInvoiceOwner(
        UUID billingCustomerId,
        UUID contractId,
        EntitlementScopeKind scopeKind,
        Long scopeId,
        Long organizationId,
        ContractSource source) {

    /** 引継ぎ・Stripe Subscription 紐付けの完了までは、請求書と契約更新の入口を分ける。 */
    public enum ContractSource {
        SCOPE, DEDICATED_LINKED, DEDICATED_PROJECTION_ONLY
    }

    public BillingInvoiceOwner(UUID billingCustomerId, UUID contractId, EntitlementScopeKind scopeKind,
                               Long scopeId, Long organizationId) {
        this(billingCustomerId, contractId, scopeKind, scopeId, organizationId, ContractSource.SCOPE);
    }
}
