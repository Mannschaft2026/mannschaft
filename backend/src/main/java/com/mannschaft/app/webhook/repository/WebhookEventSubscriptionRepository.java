package com.mannschaft.app.webhook.repository;

import com.mannschaft.app.webhook.entity.WebhookEventSubscriptionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

/**
 * Webhookイベントサブスクリプションリポジトリ。
 */
public interface WebhookEventSubscriptionRepository extends JpaRepository<WebhookEventSubscriptionEntity, Long> {

    /**
     * エンドポイントIDに紐づくサブスクリプション一覧を返す。
     *
     * @param endpointId エンドポイントID
     * @return サブスクリプションリスト
     */
    List<WebhookEventSubscriptionEntity> findByEndpointId(Long endpointId);

    /**
     * 複数エンドポイントのサブスクリプションをまとめて返す（一覧での N+1 回避用）。
     *
     * @param endpointIds エンドポイントIDの集合
     * @return サブスクリプションリスト
     */
    List<WebhookEventSubscriptionEntity> findByEndpointIdIn(Collection<Long> endpointIds);

    /**
     * 指定イベント種別をサブスクライブしているサブスクリプション一覧を返す（配信対象エンドポイント検索用）。
     *
     * @param eventType イベント種別
     * @return サブスクリプションリスト
     */
    List<WebhookEventSubscriptionEntity> findByEventType(String eventType);
}
