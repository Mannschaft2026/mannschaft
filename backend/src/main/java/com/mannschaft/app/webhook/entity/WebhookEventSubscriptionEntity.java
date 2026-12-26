package com.mannschaft.app.webhook.entity;

import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * Webhookイベントサブスクリプションエンティティ。
 * 論理削除なし。
 */
@Entity
@Table(name = "webhook_event_subscriptions",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_wes_endpoint_event", columnNames = {"endpoint_id", "event_type"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class WebhookEventSubscriptionEntity extends BaseEntity {

    @Column(nullable = false)
    private Long endpointId;

    @Column(nullable = false, length = 100)
    private String eventType;
}
