package com.mannschaft.app.webhook.repository;

import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * Webhook配信ログリポジトリ。
 */
public interface WebhookDeliveryLogRepository extends JpaRepository<WebhookDeliveryLogEntity, Long> {

    /**
     * エンドポイントIDに紐づく配信ログを作成日時降順で返す。
     *
     * @param endpointId エンドポイントID
     * @return 配信ログリスト
     */
    List<WebhookDeliveryLogEntity> findByEndpointIdOrderByCreatedAtDesc(Long endpointId);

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
     * エンドポイントごとの最新配信日時。
     */
    interface EndpointLastDelivery {

        Long getEndpointId();

        LocalDateTime getLastDeliveredAt();
    }
}
