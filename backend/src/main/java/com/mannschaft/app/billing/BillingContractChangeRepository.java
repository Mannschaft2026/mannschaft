package com.mannschaft.app.billing;

import com.mannschaft.app.common.repository.AbstractTenantAwareRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Billing Center PR6b-1: PLAN 変更 Saga 詳細行リポジトリ（{@code billing_contract_changes}）。
 *
 * <p>{@code organization_id} NULL 許容＋{@code deleted_at} 保持のため
 * {@link AbstractTenantAwareRepository} を継承する（{@link BillingContractOperationRepository} 前例）。</p>
 *
 * <p>このフェーズでは Repo 骨格のみ（起票・遷移 Service は別部隊）。</p>
 */
public interface BillingContractChangeRepository
        extends AbstractTenantAwareRepository<BillingContractChangeEntity, UUID> {

    /** 予約変更も現在価格の正常一致の証拠に混ぜない。 */
    boolean existsByContractIdAndStatusInAndDeletedAtIsNull(
            UUID contractId, List<BillingContractChangeStatus> statuses);

    /** operation 単位で取得する（{@code uk_bcc_operation}・1:1 対応）。 */
    Optional<BillingContractChangeEntity> findByOperationIdAndDeletedAtIsNull(UUID operationId);

    /** 永続化コンテキストが古くても終端状態を上書きしない条件付き更新。 */
    @Modifying
    @Query("""
            update BillingContractChangeEntity c
               set c.status = :next, c.version = c.version + 1, c.updatedAt = :updatedAt
             where c.id = :id and c.deletedAt is null and c.status = :expected
            """)
    int transitionStatus(@Param("id") UUID id,
                         @Param("expected") BillingContractChangeStatus expected,
                         @Param("next") BillingContractChangeStatus next,
                         @Param("updatedAt") Instant updatedAt);

    /** 契約×冪等キーで取得する（{@code uk_bcc_idempotency}・冪等リトライの既存行解決に使用）。 */
    Optional<BillingContractChangeEntity> findByContractIdAndIdempotencyKeyAndDeletedAtIsNull(
            UUID contractId, String idempotencyKey);

    /** 契約の変更履歴をステータス絞り込みで取得する（進行中変更の存在確認に使用）。 */
    List<BillingContractChangeEntity> findByContractIdAndStatusAndDeletedAtIsNull(
            UUID contractId, BillingContractChangeStatus status);

    /**
     * 契約の変更履歴を複数ステータスで絞り込む（PR6b-1 AC-101: 支払い待ち判定は
     * {@code PENDING_PAYMENT}/{@code REQUIRES_ACTION} の2種をまとめて見る）。
     */
    List<BillingContractChangeEntity> findByContractIdAndStatusInAndDeletedAtIsNull(
            UUID contractId, List<BillingContractChangeStatus> statuses);

    /** 主キーで取得する（deleted_at 除外）。 */
    Optional<BillingContractChangeEntity> findByIdAndDeletedAtIsNull(UUID id);

    /**
     * 複数契約ぶんの進行中変更を<b>一括</b>取得する（PR6b-1 AC-133/AC-134）。
     *
     * <p>権利サマリ投影が契約1件ごとに問い合わせると N+1 になる（契約 N 件で SQL N+1 本）ため、
     * 呼び出し元は表示対象の契約 ID をまとめて渡し、本メソッドで1本のクエリに畳む。</p>
     */
    List<BillingContractChangeEntity> findByContractIdInAndStatusInAndDeletedAtIsNull(
            List<UUID> contractIds, List<BillingContractChangeStatus> statuses);

    /**
     * {@code stripe_invoice_ref}（{@code uk_bcc_invoice}）で取得する（PR6b-1 B群 AC-37〜43）。
     *
     * <p>invoice webhook が「この invoice は upgrade の差額請求である」と判定するための入口。
     * まだ bind されていない（{@code stripe_invoice_ref IS NULL}）場合は
     * {@link com.mannschaft.app.billing.BillingContractOperationSagaService} 側の
     * {@code operation_id} 逆引き（AC-42）で解決する。</p>
     */
    Optional<BillingContractChangeEntity> findByStripeInvoiceRefAndDeletedAtIsNull(String stripeInvoiceRef);
}
