package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.EntitlementScopeKind;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * {@code billing_customers} の引き上げ（provision）を<b>独立トランザクション</b>で行う。
 *
 * <h2>なぜ別クラスに切り出すか</h2>
 * <p>{@code REQUIRES_NEW} は Spring のプロキシを経由して初めて効く。同一クラス内の
 * 自己呼び出しではプロキシを通らず伝播設定が<b>黙って無視される</b>（＝呼び出し元の
 * トランザクションに参加してしまい、この仕組みが狙った効果を失う）。
 * 自己注入で回避する手もあるがプロキシ方式に依存して壊れやすいため、別 Bean にして
 * 「必ずプロキシを通る」ことを構造で保証する。</p>
 *
 * <p>顧客の作成・競合後の再読は、予約トランザクション開始前に独立して行う。
 * UNIQUE 競合では作成トランザクションだけを巻き戻し、新しい読み取りビューで勝者を探す。
 * 後続の予約が失敗しても scope ごとの顧客行は残り、次回に再利用される。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class BillingCustomerProvisioner {

    /** {@code chk_bcu_ref_by_status}: ACTIVE は {@code psp_customer_ref} 非 NULL が条件。 */
    private static final String STATUS_ACTIVE = "ACTIVE";
    /** {@code chk_bcu_ref_by_status}: PROVISIONING は {@code psp_customer_ref} が NULL であること。 */
    private static final String STATUS_PROVISIONING = "PROVISIONING";

    private final BillingCustomerJpaRepository billingCustomerJpaRepository;
    private final Clock clock;

    /** 同一 scope の勝者を新しいトランザクションで読み直す。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public UUID findInNewTransaction(EntitlementScopeKind scopeKind, Long scopeId) {
        return billingCustomerJpaRepository.findByScopeKindAndScopeId(scopeKind, scopeId)
                .map(BillingCustomerEntity::getId)
                .orElse(null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public UUID provision(
            EntitlementScopeKind scopeKind, Long scopeId, Long organizationId, String pspCustomerRef) {
        Instant now = clock.instant();
        BillingCustomerEntity created = BillingCustomerEntity.builder()
                .scopeKind(scopeKind)
                .scopeId(scopeId)
                .organizationId(organizationId)
                .pspCustomerRef(pspCustomerRef)
                .status(pspCustomerRef == null ? STATUS_PROVISIONING : STATUS_ACTIVE)
                .provisionAttempts(0)
                .version(0L)
                .createdAt(now)
                .updatedAt(now)
                .build();
        billingCustomerJpaRepository.saveAndFlush(created);
        log.info("PR6a: billing_customers を引き上げた（F20.1 決済フロー由来の契約は billing_customer_id を"
                + "持たないため）: scopeKind={}, scopeId={}", scopeKind, scopeId);
        return created.getId();
    }
}
