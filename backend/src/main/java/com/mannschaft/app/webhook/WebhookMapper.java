package com.mannschaft.app.webhook;

import com.mannschaft.app.webhook.entity.ApiKeyEntity;
import com.mannschaft.app.webhook.entity.IncomingWebhookTokenEntity;
import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.service.ApiKeyService.ApiKeyResponse;
import com.mannschaft.app.webhook.service.IncomingWebhookService.IncomingWebhookTokenResponse;
import com.mannschaft.app.webhook.service.WebhookDeliveryService.DeliveryLogResponse;
import com.mannschaft.app.webhook.service.WebhookEndpointService.WebhookEndpointResponse;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import java.time.LocalDate;

/**
 * Webhookドメインのエンティティ → DTO 変換 MapStructマッパー。
 * <p>
 * 注意: eventTypes（購読イベント一覧）はWebhookEndpointEntityに存在しないため
 * ignore指定しており、Service層での別途取得が必要。
 * </p>
 */
@Mapper(componentModel = "spring")
public interface WebhookMapper {

    /**
     * WebhookEndpointEntity を WebhookEndpointResponse に変換する。
     * eventTypes はエンティティに保持されていないため null になる（Service層で補完）。
     * description はエンティティに存在しないため null になる。
     * lastDeliveredAt は配信ログの集計値のため null になる（Service層で補完）。
     */
    @Mapping(target = "eventTypes", ignore = true)
    @Mapping(target = "lastDeliveredAt", ignore = true)
    @Mapping(target = "failureCount", source = "consecutiveFailureCount")
    @Mapping(target = "description", ignore = true)
    @Mapping(target = "isActive", source = "active")
    WebhookEndpointResponse toEndpointResponse(WebhookEndpointEntity entity);

    /**
     * WebhookDeliveryLogEntity を DeliveryLogResponse に変換する。
     * durationMs はエンティティに保持されていないため null になる。
     * status は deliveryStatus フィールドからマッピングする。
     * failureReason は保存した文字列の解釈が要るため null になる（Service層で補完）。
     */
    @Mapping(target = "failureReason", ignore = true)
    @Mapping(target = "durationMs", ignore = true)
    @Mapping(target = "status", source = "deliveryStatus")
    @Mapping(target = "statusCode", source = "responseStatus")
    @Mapping(target = "sentAt", source = "createdAt")
    DeliveryLogResponse toDeliveryLogResponse(WebhookDeliveryLogEntity entity);

    /**
     * ApiKeyEntity を ApiKeyResponse に変換する。
     * description はエンティティに保持されていないため null になる。
     * expiresAt は LocalDateTime から LocalDate に変換する。
     */
    @Mapping(target = "description", ignore = true)
    @Mapping(target = "isActive", source = "active")
    @Mapping(target = "expiresAt",
            expression = "java(entity.getExpiresAt() != null ? entity.getExpiresAt().toLocalDate() : null)")
    @Mapping(target = "lastUsedAt",
            expression = "java(com.mannschaft.app.webhook.util.WebhookInstants.toInstant(entity.getLastUsedAt()))")
    ApiKeyResponse toApiKeyResponse(ApiKeyEntity entity);

    /**
     * IncomingWebhookTokenEntity を IncomingWebhookTokenResponse に変換する。
     * description はエンティティに保持されていないため null になる。
     */
    @Mapping(target = "description", ignore = true)
    @Mapping(target = "isActive", source = "active")
    IncomingWebhookTokenResponse toIncomingTokenResponse(IncomingWebhookTokenEntity entity);
}
