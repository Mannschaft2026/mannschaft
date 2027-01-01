package com.mannschaft.app.webhook.repository;

import com.mannschaft.app.webhook.DeliveryStatus;
import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 配信ログを送信待ちの行列として扱うリポジトリ（記録・claim・結果の反映・回収・手動再送の宛先の照会）。
 * 一覧などの読み取りは {@link WebhookDeliveryLogRepository} に置く。
 */
public interface WebhookDeliveryQueueRepository extends JpaRepository<WebhookDeliveryLogEntity, Long> {

    /**
     * 送信待ち（PENDING）の行を作る。同じ宛先・同じ event_id の行が既にあれば、何も変えず例外も投げない。
     * （接続が一致行数を返す設定なので、影響行数では新規と重複を見分けられない。そのため件数は返さない）
     */
    default void insertIfAbsent(Long endpointId, String eventType, UUID eventId, String requestPayload, Instant now) {
        insertPendingRow(endpointId, eventType, eventId.toString(), requestPayload, micros(now));
    }

    /**
     * 送信時刻の来た行を1件だけ {@code FOR UPDATE SKIP LOCKED} で取る。他のトランザクションが取った行は待たずに飛ばす。
     *
     * <p>READ COMMITTED のトランザクションで呼び、同じトランザクションの中で
     * {@link WebhookDeliveryLogEntity#claim} する。状態ごとに分けて問い合わせるのは、
     * {@code IN} で両方を並べ替えると該当する全行をロックし、並行する claim が何も取れなくなるため。
     * 再送は1件につき3回までなので、先に取っても新しい行が待たされ続けることはない。</p>
     */
    default Optional<WebhookDeliveryLogEntity> lockNextDue(Instant now) {
        return lockNextDueByStatus(DeliveryStatus.RETRYING.name(), micros(now))
                .or(() -> lockNextDueByStatus(DeliveryStatus.PENDING.name(), micros(now)));
    }

    /**
     * 送信中で {@code claimToken} が一致する行にだけ、結果を反映する。
     * 回収や再 claim で世代が変わっていれば何もしない。行を読み込んでいない新しいトランザクションで呼ぶ。
     *
     * @param transition {@link WebhookDeliveryLogEntity#markSucceeded} か {@link WebhookDeliveryLogEntity#markFailed}
     * @return 反映した行数（古い世代なら0）
     */
    default int applyClaimedResult(Long id, UUID claimToken, Consumer<WebhookDeliveryLogEntity> transition) {
        Optional<WebhookDeliveryLogEntity> row = lockClaimed(id, claimToken);
        row.ifPresent(transition);
        return row.isPresent() ? 1 : 0;
    }

    /**
     * {@code claimedBefore} より前に claim されたまま止まった行を、送信待ちに戻す。
     * 失敗には数えず、再送回数と送信時刻は変えない。READ COMMITTED のトランザクションで呼ぶ。
     *
     * @return 戻した行数
     */
    default int releaseExpiredClaims(Instant claimedBefore, Instant now) {
        return releaseClaimsBefore(micros(claimedBefore), micros(now));
    }

    /**
     * 止めた宛先の送信待ちを、送らずに FAILED にする。READ COMMITTED のトランザクションで呼ぶ。
     *
     * <p>他のトランザクションが触っている行は待たずに飛ばす。記録中の行は宛先の行のロックを待っていることがあり、
     * こちらも待つと循環する。飛ばした行は、claim のときに宛先の停止を見て FAILED になる。</p>
     *
     * @return FAILED にした行数
     */
    default int discardWaiting(Long endpointId, String reason, Instant now) {
        List<Long> ids = lockWaitingIds(endpointId);
        return ids.isEmpty() ? 0 : failRows(ids, reason, micros(now));
    }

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
     * 手動再送の宛先。
     */
    interface RetryTarget {

        String getScopeType();

        Long getScopeId();

        /** ACTIVE / INACTIVE / DELETED。 */
        String getEndpointState();
    }

    // 以下は上の default メソッドの SQL。時刻はエポックからのマイクロ秒で受け、JVM・接続のゾーンに依らず
    // UTC の DATETIME(6) にする（TeamNotificationOutboxRepository と同じ作法）。

    /** {@link #insertIfAbsent} の SQL。 */
    @Modifying
    @Query(value = """
            INSERT INTO webhook_delivery_logs
                (endpoint_id, event_type, event_id, request_payload, delivery_status, retry_count,
                 next_attempt_at, created_at, updated_at)
            VALUES
                (:endpointId, :eventType, :eventId, :requestPayload, 'PENDING', 0,
                 TIMESTAMPADD(MICROSECOND, :nowMicros, '1970-01-01 00:00:00'), TIMESTAMPADD(MICROSECOND, :nowMicros, '1970-01-01 00:00:00'), TIMESTAMPADD(MICROSECOND, :nowMicros, '1970-01-01 00:00:00'))
            ON DUPLICATE KEY UPDATE id = id
            """, nativeQuery = true)
    void insertPendingRow(@Param("endpointId") Long endpointId,
                          @Param("eventType") String eventType,
                          @Param("eventId") String eventId,
                          @Param("requestPayload") String requestPayload,
                          @Param("nowMicros") long nowMicros);

    /** {@link #lockNextDue} の SQL。索引の順に読んで1行で止まるよう、索引を指定する。 */
    @Query(value = """
            SELECT * FROM webhook_delivery_logs FORCE INDEX (idx_wdl_status_next)
             WHERE delivery_status = :status
               AND next_attempt_at <= TIMESTAMPADD(MICROSECOND, :nowMicros, '1970-01-01 00:00:00')
             ORDER BY next_attempt_at, id
             LIMIT 1
             FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<WebhookDeliveryLogEntity> lockNextDueByStatus(@Param("status") String status,
                                                           @Param("nowMicros") long nowMicros);

    /** {@link #applyClaimedResult} の検索。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT l FROM WebhookDeliveryLogEntity l
            WHERE l.id = :id
              AND l.claimToken = :claimToken
              AND l.deliveryStatus = com.mannschaft.app.webhook.DeliveryStatus.SENDING
            """)
    Optional<WebhookDeliveryLogEntity> lockClaimed(@Param("id") Long id, @Param("claimToken") UUID claimToken);

    /** {@link #releaseExpiredClaims} の SQL。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE webhook_delivery_logs
               SET delivery_status = IF(retry_count = 0, 'PENDING', 'RETRYING'),
                   claim_token = NULL,
                   claimed_at = NULL,
                   updated_at = TIMESTAMPADD(MICROSECOND, :nowMicros, '1970-01-01 00:00:00')
             WHERE delivery_status = 'SENDING'
               AND claimed_at < TIMESTAMPADD(MICROSECOND, :claimedBeforeMicros, '1970-01-01 00:00:00')
            """, nativeQuery = true)
    int releaseClaimsBefore(@Param("claimedBeforeMicros") long claimedBeforeMicros,
                            @Param("nowMicros") long nowMicros);

    /** {@link #discardWaiting} の検索。 */
    @Query(value = """
            SELECT id FROM webhook_delivery_logs FORCE INDEX (uq_wdl_endpoint_event)
             WHERE endpoint_id = :endpointId
               AND delivery_status IN ('PENDING', 'RETRYING')
             FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<Long> lockWaitingIds(@Param("endpointId") Long endpointId);

    /** {@link #discardWaiting} の更新。 */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE webhook_delivery_logs
               SET delivery_status = 'FAILED',
                   error_message = :reason,
                   next_attempt_at = NULL,
                   updated_at = TIMESTAMPADD(MICROSECOND, :nowMicros, '1970-01-01 00:00:00')
             WHERE id IN (:ids)
            """, nativeQuery = true)
    int failRows(@Param("ids") List<Long> ids, @Param("reason") String reason, @Param("nowMicros") long nowMicros);

    private static long micros(Instant instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, instant);
    }
}
