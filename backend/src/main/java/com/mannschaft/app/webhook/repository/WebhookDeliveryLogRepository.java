package com.mannschaft.app.webhook.repository;

import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Webhook配信ログリポジトリ。
 */
public interface WebhookDeliveryLogRepository extends JpaRepository<WebhookDeliveryLogEntity, Long> {

    /**
     * エンドポイントIDに紐づく配信ログを作成日時降順で1ページ返す。
     * 作成日時は秒単位なので、同じ秒の行がページの境目で重複・欠落しないよう ID でも並べる。
     *
     * @param endpointId エンドポイントID
     * @param pageable   ページ指定
     * @return 配信ログの1ページ
     */
    Page<WebhookDeliveryLogEntity> findByEndpointIdOrderByCreatedAtDescIdDesc(Long endpointId, Pageable pageable);

    /**
     * 配信ログの行をロックして返す（手動再送用）。同じトランザクションで先に読み込んでいると古い内容のままになる。
     *
     * @param id 配信ログID
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT l FROM WebhookDeliveryLogEntity l WHERE l.id = :id")
    Optional<WebhookDeliveryLogEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * 手動再送の認可と可否の判定に使う、配信ログの宛先を返す。
     * 削除済みの宛先はエンティティの絞り込みで見えないので、SQL で引く。
     *
     * @param id 配信ログID
     */
    @Query(value = """
            SELECT e.scope_type AS scopeType,
                   e.scope_id AS scopeId,
                   CASE WHEN e.deleted_at IS NOT NULL THEN 'DELETED'
                        WHEN e.is_active THEN 'ACTIVE'
                        ELSE 'INACTIVE' END AS endpointState
              FROM webhook_delivery_logs l
              JOIN webhook_endpoints e ON e.id = l.endpoint_id
             WHERE l.id = :id
            """, nativeQuery = true)
    Optional<RetryTarget> findRetryTargetById(@Param("id") Long id);

    /**
     * 複数エンドポイントの最新配信日時をまとめて返す。配信ログの無いエンドポイントは結果に含まれない。
     *
     * @param endpointIds エンドポイントIDの集合
     * @return エンドポイントごとの最新配信日時
     */
    @Query("""
            SELECT l.endpointId AS endpointId, MAX(l.createdAt) AS lastDeliveredAt
            FROM WebhookDeliveryLogEntity l
            WHERE l.endpointId IN :endpointIds
            GROUP BY l.endpointId
            """)
    List<EndpointLastDelivery> findLastDeliveredAtByEndpointIds(
            @Param("endpointIds") Collection<Long> endpointIds);

    /**
     * 手動再送の宛先。
     */
    interface RetryTarget {

        String getScopeType();

        Long getScopeId();

        /** ACTIVE / INACTIVE / DELETED。 */
        String getEndpointState();
    }

    /**
     * エンドポイントごとの最新配信日時。
     */
    interface EndpointLastDelivery {

        Long getEndpointId();

        LocalDateTime getLastDeliveredAt();
    }
}
