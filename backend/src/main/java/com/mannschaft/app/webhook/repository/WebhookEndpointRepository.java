package com.mannschaft.app.webhook.repository;

import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * Webhookエンドポイントリポジトリ。
 */
public interface WebhookEndpointRepository extends JpaRepository<WebhookEndpointEntity, Long> {

    /**
     * スコープに紐づく、削除済みを除くすべてのエンドポイントを ID 昇順で返す（無効・自動停止も含む）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return エンドポイントリスト
     */
    List<WebhookEndpointEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderById(
            String scopeType, Long scopeId);

    /**
     * 認可と URL の検査に使う項目だけを返す。エンティティを読み込まないので、
     * 続けて {@link #findByIdForUpdate} を呼べば最新の行が得られる。
     */
    @Query("""
            SELECT e.scopeType AS scopeType, e.scopeId AS scopeId, e.url AS url
            FROM WebhookEndpointEntity e
            WHERE e.id = :id
            """)
    Optional<EndpointTarget> findTargetById(@Param("id") Long id);

    /**
     * 宛先の行をロックして返す。配信結果の記録（失敗回数・自動停止）と画面からの更新が、
     * 互いの変更を巻き戻さないようにする。同じトランザクションで先に読み込んでいると古い内容のままになる。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM WebhookEndpointEntity e WHERE e.id = :id")
    Optional<WebhookEndpointEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * スコープに紐づく（削除済みを除く）エンドポイント数を返す。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 件数
     */
    int countByScopeTypeAndScopeIdAndDeletedAtIsNull(String scopeType, Long scopeId);

    /** 宛先の行をロックして返す。失敗回数・停止の状態を変える前に使う。削除済みなら空。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM WebhookEndpointEntity e WHERE e.id = :id")
    Optional<WebhookEndpointEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * 指定 scope の宛先のうち、有効（未削除）で指定種別を購読しているものを返す。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param eventType 種別の識別子（{@code WebhookEventType#keyFor} の値）
     * @return 配信対象のエンドポイント（ID 昇順）
     */
    @Query("""
            SELECT e FROM WebhookEndpointEntity e
            WHERE e.scopeType = :scopeType
              AND e.scopeId = :scopeId
              AND e.isActive = true
              AND e.deletedAt IS NULL
              AND EXISTS (SELECT 1 FROM WebhookEventSubscriptionEntity s
                          WHERE s.endpointId = e.id AND s.eventType = :eventType)
            ORDER BY e.id
            """)
    List<WebhookEndpointEntity> findDeliveryTargets(@Param("scopeType") String scopeType,
                                                    @Param("scopeId") Long scopeId,
                                                    @Param("eventType") String eventType);

    /** {@link #findTargetById} の結果。 */
    interface EndpointTarget {

        String getScopeType();

        Long getScopeId();

        String getUrl();
    }
}
