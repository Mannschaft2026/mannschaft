package com.mannschaft.app.webhook.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.SQLRestriction;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import com.mannschaft.app.common.token.PlaintextSecretRequired;

/**
 * Webhookエンドポイントエンティティ。
 */
@Entity
@Table(name = "webhook_endpoints")
@SQLRestriction("deleted_at IS NULL")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class WebhookEndpointEntity extends BaseEntity {

    /** 最終失敗がこの回数続いたら自動停止する。 */
    private static final int AUTO_DISABLE_THRESHOLD = 10;

    /** 前の失敗からこの時間以上あいた失敗は、1から数え直す。 */
    private static final Duration FAILURE_STREAK_WINDOW = Duration.ofHours(24);

    @Column(nullable = false, length = 50)
    private String scopeType;

    @Column(nullable = false)
    private Long scopeId;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false, length = 1000)
    private String url;

    @PlaintextSecretRequired(reason = "送信 Webhook の HMAC 署名に平文の鍵が要るため。暗号化保管の棚卸しは別 CMP で扱う")
    @Column(nullable = false, length = 64)
    private String signingSecret;

    @Column(nullable = false)
    @Builder.Default
    private boolean isActive = true;

    @Column(nullable = false)
    @Builder.Default
    private int timeoutMs = 5000;

    @Column(nullable = false)
    @Builder.Default
    private int consecutiveFailureCount = 0;

    /** 最後に最終失敗した時刻（再送し尽くした失敗だけを記録する）。 */
    private Instant lastFailureAt;

    /** 本文の形式。 */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @ColumnDefault("'GENERIC'")
    @Builder.Default
    private WebhookDeliveryFormat deliveryFormat = WebhookDeliveryFormat.GENERIC;

    /** 失敗の連続で自動停止した時刻。自動停止していなければ null。 */
    private Instant autoDisabledAt;

    @Column(nullable = false)
    private Long createdBy;

    @Version
    private Long version;

    private LocalDateTime deletedAt;

    /**
     * エンドポイント情報を更新する。
     * managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する。
     * （toBuilder().build() は継承フィールド id を引き継がず INSERT 化するため使用しない）
     */
    public void applyUpdate(String name, String url, Integer timeoutMs) {
        this.name = name;
        this.url = url;
        this.timeoutMs = timeoutMs;
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
    }

    /**
     * 無効な宛先を再開する。失敗回数と自動停止の時刻も消す。
     * 有効な宛先には何もしない（名前などの保存に is_active=true が付いてきても、数えた回数を消さない）。
     */
    public void activate() {
        if (isActive) {
            return;
        }
        this.isActive = true;
        this.consecutiveFailureCount = 0;
        this.autoDisabledAt = null;
    }

    /**
     * エンドポイントを無効化する。
     */
    public void deactivate() {
        this.isActive = false;
    }

    /**
     * 連続失敗カウントをインクリメントし、最終失敗日時を更新する。
     */
    public void recordFailure() {
        this.consecutiveFailureCount++;
        this.lastFailureAt = Instant.now();
    }

    /**
     * 再送し尽くした最終失敗を1回数え、連続10回に達したら自動停止する。
     * 再送の途中の失敗とテスト送信では呼ばない。
     *
     * @return この呼び出しで自動停止したら true（既に無効だった宛先は false）
     */
    public boolean recordFinalFailure(Instant now) {
        boolean streakBroken = lastFailureAt == null
                || !now.isBefore(lastFailureAt.plus(FAILURE_STREAK_WINDOW));
        this.consecutiveFailureCount = streakBroken ? 1 : consecutiveFailureCount + 1;
        this.lastFailureAt = now;
        if (!isActive || consecutiveFailureCount < AUTO_DISABLE_THRESHOLD) {
            return false;
        }
        this.isActive = false;
        this.autoDisabledAt = now;
        return true;
    }

    /**
     * 連続失敗カウントをリセットする（成功時）。
     */
    public void resetFailureCount() {
        this.consecutiveFailureCount = 0;
    }
}
