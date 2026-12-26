package com.mannschaft.app.webhook.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.webhook.DeliveryStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Webhook配信ログエンティティ。
 * 論理削除なし。
 */
@Entity
@Table(name = "webhook_delivery_logs",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_wdl_endpoint_event", columnNames = {"endpoint_id", "event_id"}),
        indexes = {
                @Index(name = "idx_wdl_status_next", columnList = "delivery_status, next_attempt_at"),
                @Index(name = "idx_wdl_created", columnList = "created_at")
        })
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class WebhookDeliveryLogEntity extends BaseEntity {

    /** 1回目・2回目・3回目の失敗から、次に送るまでの間隔。使い切ったら最終失敗にする。 */
    private static final List<Duration> RETRY_DELAYS =
            List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30));

    @Column(nullable = false)
    private Long endpointId;

    @Column(nullable = false, length = 100)
    private String eventType;

    @Column(nullable = false, length = 36)
    private String eventId;

    @Column(columnDefinition = "MEDIUMTEXT")
    private String requestPayload;

    private Integer responseStatus;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private DeliveryStatus deliveryStatus;

    @Column(nullable = false)
    @Builder.Default
    private int retryCount = 0;

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    /** 次に送る時刻。送信待ち（PENDING・RETRYING）のときだけ意味を持つ。 */
    private Instant nextAttemptAt;

    /** claim の世代。結果はこの値が一致するときだけ書ける。 */
    @Column(columnDefinition = "BINARY(16)")
    private UUID claimToken;

    /** claim した時刻。古いものは回収の対象になる。 */
    private Instant claimedAt;

    /**
     * 配信結果を反映する。
     * managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する。
     * （toBuilder().build() は継承フィールド id を引き継がず INSERT 化するため使用しない）
     */
    public void applyDeliveryResult(Integer responseStatus, DeliveryStatus deliveryStatus, String errorMessage) {
        this.responseStatus = responseStatus;
        this.deliveryStatus = deliveryStatus;
        this.errorMessage = errorMessage;
    }

    /**
     * 送信時刻の来た行（PENDING・RETRYING）を送信中にする。
     *
     * @param token この送信の世代。結果はこの値を示した者だけが書ける
     * @throws IllegalStateException 送信待ちでない、または送信時刻が来ていないとき
     */
    public void claim(UUID token, Instant now) {
        boolean waiting = deliveryStatus == DeliveryStatus.PENDING || deliveryStatus == DeliveryStatus.RETRYING;
        if (!waiting || nextAttemptAt == null || now.isBefore(nextAttemptAt)) {
            throw new IllegalStateException("claim できない配信ログ: id=" + getId()
                    + " status=" + deliveryStatus + " nextAttemptAt=" + nextAttemptAt);
        }
        this.deliveryStatus = DeliveryStatus.SENDING;
        this.claimToken = token;
        this.claimedAt = now;
    }

    /**
     * 送信中の行を成功で終える。
     *
     * @throws IllegalStateException 送信中でないとき
     */
    public void markSucceeded(int responseStatus) {
        requireStatus(DeliveryStatus.SENDING);
        this.deliveryStatus = DeliveryStatus.SUCCESS;
        this.responseStatus = responseStatus;
        this.errorMessage = null;
        this.nextAttemptAt = null;
        releaseClaim();
    }

    /**
     * 送信中の行の失敗を記録する。3回目までは1分・5分・30分後の再送を予約し、4回目で FAILED にする。
     *
     * @param responseStatus HTTP の応答。応答が無かったら null
     * @param errorMessage   分類した文言（例外文や応答本文を渡さない）
     * @return 再送し尽くした最終失敗なら true
     * @throws IllegalStateException 送信中でないとき
     */
    public boolean markFailed(Integer responseStatus, String errorMessage, Instant now) {
        requireStatus(DeliveryStatus.SENDING);
        this.responseStatus = responseStatus;
        this.errorMessage = errorMessage;
        releaseClaim();
        if (retryCount >= RETRY_DELAYS.size()) {
            this.deliveryStatus = DeliveryStatus.FAILED;
            this.nextAttemptAt = null;
            return true;
        }
        this.deliveryStatus = DeliveryStatus.RETRYING;
        this.nextAttemptAt = now.plus(RETRY_DELAYS.get(retryCount));
        this.retryCount++;
        return false;
    }

    /**
     * 送信待ち・送信中の行を、送らずに FAILED で終える（期限切れ・宛先の停止や削除・公開範囲の変更）。
     * 宛先の失敗ではないので、呼び出し側は {@link WebhookEndpointEntity#recordFinalFailure} を呼ばない。
     *
     * @param reason 分類した文言
     * @throws IllegalStateException 既に終わっているとき
     */
    public void markDiscarded(String reason) {
        if (deliveryStatus == DeliveryStatus.SUCCESS || deliveryStatus == DeliveryStatus.FAILED) {
            throw new IllegalStateException("終わった配信ログは変えられない: id=" + getId()
                    + " status=" + deliveryStatus);
        }
        this.deliveryStatus = DeliveryStatus.FAILED;
        this.errorMessage = reason;
        this.nextAttemptAt = null;
        releaseClaim();
    }

    /**
     * FAILED の行を手動で送り直す。同じ event_id のまま、再送回数を最初から数え直す。
     *
     * @throws IllegalStateException FAILED でないとき
     */
    public void requeueManually(Instant now) {
        requireStatus(DeliveryStatus.FAILED);
        this.deliveryStatus = DeliveryStatus.PENDING;
        this.retryCount = 0;
        this.nextAttemptAt = now;
        this.responseStatus = null;
        this.errorMessage = null;
    }

    private void requireStatus(DeliveryStatus expected) {
        if (deliveryStatus != expected) {
            throw new IllegalStateException("配信ログの状態が違う: id=" + getId()
                    + " expected=" + expected + " actual=" + deliveryStatus);
        }
    }

    private void releaseClaim() {
        this.claimToken = null;
        this.claimedAt = null;
    }
}
