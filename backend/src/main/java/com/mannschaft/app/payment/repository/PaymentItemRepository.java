package com.mannschaft.app.payment.repository;

import com.mannschaft.app.payment.entity.PaymentItemEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 支払い項目リポジトリ。
 */
public interface PaymentItemRepository extends JpaRepository<PaymentItemEntity, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PaymentItemEntity p WHERE p.id = :id")
    Optional<PaymentItemEntity> findByIdForUpdate(@Param("id") Long id);


    /**
     * チーム指定で支払い項目一覧を取得する（表示順序昇順）。
     */
    Page<PaymentItemEntity> findByTeamIdOrderByDisplayOrderAsc(Long teamId, Pageable pageable);

    /**
     * 組織指定で支払い項目一覧を取得する（表示順序昇順）。
     */
    Page<PaymentItemEntity> findByOrganizationIdOrderByDisplayOrderAsc(Long organizationId, Pageable pageable);

    /**
     * チーム指定で支払い項目一覧を取得する（ページネーションなし）。
     */
    List<PaymentItemEntity> findByTeamIdOrderByDisplayOrderAsc(Long teamId);

    /**
     * 組織指定で支払い項目一覧を取得する（ページネーションなし）。
     */
    List<PaymentItemEntity> findByOrganizationIdOrderByDisplayOrderAsc(Long organizationId);

    /**
     * ID とチーム ID で支払い項目を取得する。
     */
    Optional<PaymentItemEntity> findByIdAndTeamId(Long id, Long teamId);

    /**
     * ID と組織 ID で支払い項目を取得する。
     */
    Optional<PaymentItemEntity> findByIdAndOrganizationId(Long id, Long organizationId);

    /**
     * Stripe Price ID で支払い項目を取得する（Webhook 受信時の逆引き用）。
     */
    Optional<PaymentItemEntity> findByStripePriceId(String stripePriceId);

    /** 論理削除後も過去の支払い証憑を生成できる、領収書専用の不変項目射影。 */
    @Query(value = "SELECT name, team_id AS teamId, organization_id AS organizationId "
            + "FROM payment_items WHERE id = :id", nativeQuery = true)
    Optional<PaymentItemReceiptContext> findReceiptContextById(@Param("id") Long id);

    /**
     * 本人の支払い履歴表示用に、論理削除済みを含む支払い項目文脈をページ単位で取得する。
     *
     * <p>履歴は削除後も領収書・監査のため保持する。Entity の {@code @SQLRestriction} を通す
     * JPQL では削除済み項目が失われるため、単件領収書取得と同じ native query を使う。</p>
     */
    @Query(value = "SELECT id, name, type, amount, currency, team_id AS teamId, "
            + "organization_id AS organizationId FROM payment_items WHERE id IN (:ids)", nativeQuery = true)
    List<PaymentItemListContext> findPaymentListContextsByIds(@Param("ids") List<Long> ids);

    interface PaymentItemReceiptContext {
        String getName();
        Long getTeamId();
        Long getOrganizationId();
    }

    interface PaymentItemListContext extends PaymentItemReceiptContext {
        Long getId();
        String getType();
        java.math.BigDecimal getAmount();
        String getCurrency();
    }
}
