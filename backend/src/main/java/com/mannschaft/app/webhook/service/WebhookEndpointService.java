package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.webhook.WebhookErrorCode;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.entity.WebhookEventSubscriptionEntity;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository.EndpointLastDelivery;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import com.mannschaft.app.webhook.repository.WebhookEventSubscriptionRepository;
import com.mannschaft.app.webhook.util.SsrfGuard;
import com.mannschaft.app.webhook.util.WebhookInstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import com.mannschaft.app.common.token.PlaintextSecretRequired;

/**
 * Webhookエンドポイント管理サービス。
 * Outgoing Webhookのエンドポイント登録・更新・削除・照会を担う。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class WebhookEndpointService {

    /** エンドポイント上限数 */
    private static final int MAX_ENDPOINTS_PER_SCOPE = 10;

    private final WebhookEndpointRepository endpointRepository;
    private final WebhookEventSubscriptionRepository subscriptionRepository;
    private final WebhookDeliveryLogRepository deliveryLogRepository;
    private final SsrfGuard ssrfGuard;
    private final AccessControlService accessControlService;

    // ========================================
    // DTOクラス定義
    // ========================================

    /**
     * Webhookエンドポイント作成リクエストDTO。
     */
    public record CreateWebhookEndpointRequest(
            String scopeType,
            Long scopeId,
            String name,
            String url,
            String description,
            Integer timeoutMs,
            List<String> eventTypes
    ) {}

    /**
     * Webhookエンドポイント更新リクエストDTO。
     * nullフィールドは変更なしとして扱う。
     */
    public record UpdateWebhookEndpointRequest(
            String name,
            String url,
            String description,
            Integer timeoutMs,
            Boolean isActive,
            List<String> eventTypes
    ) {}

    /**
     * WebhookエンドポイントレスポンスDTO（signingSecretを含まない）。
     *
     * @param lastDeliveredAt 最新の配信ログの作成日時（成否は問わない）。配信ログが無ければ null
     * @param failureCount    連続失敗回数
     */
    public record WebhookEndpointResponse(
            Long id,
            String scopeType,
            Long scopeId,
            String name,
            String url,
            boolean isActive,
            String description,
            int timeoutMs,
            List<String> eventTypes,
            Instant lastDeliveredAt,
            int failureCount,
            LocalDateTime createdAt
    ) {}

    /**
     * Webhookエンドポイント作成時レスポンスDTO（signingSecretを含む・作成時1回のみ）。
     */
    public record WebhookEndpointCreatedResponse(
            Long id,
            String scopeType,
            Long scopeId,
            String name,
            String url,
            boolean isActive,
            String description,
            int timeoutMs,
            List<String> eventTypes,
            LocalDateTime createdAt,
            String signingSecret
    ) {}

    // ========================================
    // 公開メソッド
    // ========================================

    /**
     * Webhookエンドポイントを作成する。
     * <ul>
     *   <li>SSRF対策: URLをSSRFガードで検証</li>
     *   <li>スコープ内上限（10件）チェック</li>
     *   <li>signingSecretはランダム32バイトをBase64エンコードして生成</li>
     *   <li>購読イベント(eventTypes)をサブスクリプションとして保存</li>
     * </ul>
     *
     * @param createdBy 作成者ユーザーID
     * @param req       作成リクエスト
     * @return 作成されたエンドポイント（signingSecret含む）
     */
    @PlaintextSecretRequired(reason = "送信 Webhook の HMAC 署名に平文の鍵が要るため。暗号化保管の棚卸しは別 CMP で扱う")
    @Transactional
    public ApiResponse<WebhookEndpointCreatedResponse> createEndpoint(Long createdBy, CreateWebhookEndpointRequest req) {
        // 認可: 作成先スコープの ADMIN/DEPUTY_ADMIN のみ作成可能
        accessControlService.checkAdminOrAbove(createdBy, req.scopeId(), req.scopeType());

        // SSRF対策: URLを検証
        validateUrl(req.url());

        // スコープ内エンドポイント数チェック（論理削除済みを除く）
        int count = endpointRepository.countByScopeTypeAndScopeIdAndDeletedAtIsNull(req.scopeType(), req.scopeId());
        if (count >= MAX_ENDPOINTS_PER_SCOPE) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_004);
        }

        // signingSecretをランダム32バイトのBase64文字列として生成
        byte[] randomBytes = new byte[32];
        new SecureRandom().nextBytes(randomBytes);
        String signingSecret = Base64.getEncoder().encodeToString(randomBytes);

        // エンドポイントエンティティを保存
        WebhookEndpointEntity entity = WebhookEndpointEntity.builder()
                .scopeType(req.scopeType())
                .scopeId(req.scopeId())
                .name(req.name())
                .url(req.url())
                .signingSecret(signingSecret)
                .timeoutMs(req.timeoutMs() != null ? req.timeoutMs() : 10000)
                .createdBy(createdBy)
                .build();

        WebhookEndpointEntity saved = endpointRepository.save(entity);

        // 購読イベントを保存
        if (req.eventTypes() != null && !req.eventTypes().isEmpty()) {
            saveSubscriptions(saved.getId(), req.eventTypes());
        }

        log.info("Webhookエンドポイント作成: id={}, scope={}/{}, url={}", saved.getId(), req.scopeType(), req.scopeId(), req.url());

        // 購読イベント一覧を取得してレスポンス返却（signingSecretを作成時のみ含める）
        List<String> eventTypes = getEventTypes(saved.getId());
        WebhookEndpointCreatedResponse response = toCreatedResponse(saved, eventTypes, signingSecret);
        return ApiResponse.of(response);
    }

    /**
     * Webhookエンドポイントを取得する。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param id          エンドポイントID
     * @return エンドポイント情報
     */
    public ApiResponse<WebhookEndpointResponse> getEndpoint(Long actorUserId, Long id) {
        // ★BOLA対策: pathのidから対象entityを先にfetchし、entity由来のscopeで認可する
        WebhookEndpointEntity entity = findEndpointOrThrow(id);
        accessControlService.checkAdminOrAbove(actorUserId, entity.getScopeId(), entity.getScopeType());

        return ApiResponse.of(toResponses(List.of(entity)).getFirst());
    }

    /**
     * スコープに紐づくWebhookエンドポイント一覧を取得する。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @return エンドポイント一覧
     */
    public ApiResponse<List<WebhookEndpointResponse>> listEndpoints(Long actorUserId, String scopeType, Long scopeId) {
        // 認可: 一覧取得先スコープの ADMIN/DEPUTY_ADMIN のみ閲覧可能（クエリ引数のscopeがそのまま照会対象）
        accessControlService.checkAdminOrAbove(actorUserId, scopeId, scopeType);

        List<WebhookEndpointEntity> entities =
                endpointRepository.findByScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(scopeType, scopeId);
        return ApiResponse.of(toResponses(entities));
    }

    /**
     * Webhookエンドポイントを更新する。
     * <ul>
     *   <li>URL変更時はSSRFガードで再検証</li>
     *   <li>eventTypesが渡された場合は購読を差分更新（空配列は全解除、nullは変更なし）</li>
     * </ul>
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param id          エンドポイントID
     * @param req         更新リクエスト
     * @return 更新後エンドポイント情報
     */
    @Transactional
    public ApiResponse<WebhookEndpointResponse> updateEndpoint(Long actorUserId, Long id, UpdateWebhookEndpointRequest req) {
        // ★BOLA対策: pathのidから対象entityを先にfetchし、entity由来のscopeで認可する
        WebhookEndpointEntity entity = findEndpointOrThrow(id);
        accessControlService.checkAdminOrAbove(actorUserId, entity.getScopeId(), entity.getScopeType());

        // URL変更時はSSRFガードで再検証
        String newUrl = req.url() != null ? req.url() : entity.getUrl();
        if (req.url() != null && !req.url().equals(entity.getUrl())) {
            validateUrl(req.url());
        }

        // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
        // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
        entity.applyUpdate(
                req.name() != null ? req.name() : entity.getName(),
                newUrl,
                req.timeoutMs() != null ? req.timeoutMs() : entity.getTimeoutMs()
        );

        WebhookEndpointEntity saved = endpointRepository.save(entity);

        if (req.isActive() != null) {
            if (req.isActive()) {
                saved.activate();
            } else {
                saved.deactivate();
            }
            saved = endpointRepository.save(saved);
        }

        if (req.eventTypes() != null) {
            syncSubscriptions(id, req.eventTypes());
        }

        log.info("Webhookエンドポイント更新: id={}", id);
        return ApiResponse.of(toResponses(List.of(saved)).getFirst());
    }

    /**
     * Webhookエンドポイントを論理削除する。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param id          エンドポイントID
     */
    @Transactional
    public void deleteEndpoint(Long actorUserId, Long id) {
        // ★BOLA対策: pathのidから対象entityを先にfetchし、entity由来のscopeで認可する
        WebhookEndpointEntity entity = findEndpointOrThrow(id);
        accessControlService.checkAdminOrAbove(actorUserId, entity.getScopeId(), entity.getScopeType());

        entity.softDelete();
        endpointRepository.save(entity);
        log.info("Webhookエンドポイント論理削除: id={}", id);
    }

    // ========================================
    // 内部メソッド
    // ========================================

    /**
     * IDでエンドポイントを取得する。見つからない場合は WEBHOOK_001 例外。
     */
    WebhookEndpointEntity findEndpointOrThrow(Long id) {
        return endpointRepository.findById(id)
                .orElseThrow(() -> new BusinessException(WebhookErrorCode.WEBHOOK_001));
    }

    /**
     * URLをSSRFガードで検証する。ホスト名を解決できない場合は WEBHOOK_015（400）例外。
     */
    private void validateUrl(String url) {
        try {
            ssrfGuard.validate(url);
        } catch (UnknownHostException e) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_015, e);
        }
    }

    /**
     * エンドポイントの購読イベント種別一覧を取得する。
     */
    private List<String> getEventTypes(Long endpointId) {
        return subscriptionRepository.findByEndpointId(endpointId)
                .stream()
                .map(WebhookEventSubscriptionEntity::getEventType)
                .collect(Collectors.toList());
    }

    /**
     * 購読イベント種別リストをWebhookEventSubscriptionEntityとして保存する。
     */
    private void saveSubscriptions(Long endpointId, Collection<String> eventTypes) {
        List<WebhookEventSubscriptionEntity> subscriptions = eventTypes.stream()
                .distinct()
                .map(eventType -> (WebhookEventSubscriptionEntity) WebhookEventSubscriptionEntity.builder()
                        .endpointId(endpointId)
                        .eventType(eventType)
                        .build())
                .collect(Collectors.toList());
        subscriptionRepository.saveAll(subscriptions);
    }

    /**
     * 購読を指定の一覧に合わせる。外れたものだけ削除し、増えたものだけ追加する。
     *
     * <p>全削除してから入れ直すと、主キーが IDENTITY のため INSERT が DELETE より先に発行され、
     * 残すイベントが uq_wes_endpoint_event（endpoint_id, event_type）に違反する。</p>
     */
    private void syncSubscriptions(Long endpointId, List<String> eventTypes) {
        List<WebhookEventSubscriptionEntity> existing = subscriptionRepository.findByEndpointId(endpointId);
        Set<String> requested = new LinkedHashSet<>(eventTypes);

        subscriptionRepository.deleteAll(existing.stream()
                .filter(s -> !requested.contains(s.getEventType()))
                .toList());

        existing.forEach(s -> requested.remove(s.getEventType()));
        saveSubscriptions(endpointId, requested);
    }

    /**
     * エンティティ一覧をレスポンスDTOに変換する。購読と最終配信日時はエンドポイント数によらず
     * それぞれ1回の問い合わせでまとめて取得する。
     */
    private List<WebhookEndpointResponse> toResponses(List<WebhookEndpointEntity> entities) {
        if (entities.isEmpty()) {
            return List.of();
        }
        List<Long> ids = entities.stream().map(WebhookEndpointEntity::getId).toList();
        Map<Long, List<String>> eventTypes = subscriptionRepository.findByEndpointIdIn(ids).stream()
                .collect(Collectors.groupingBy(WebhookEventSubscriptionEntity::getEndpointId,
                        Collectors.mapping(WebhookEventSubscriptionEntity::getEventType, Collectors.toList())));
        Map<Long, Instant> lastDeliveredAt = deliveryLogRepository.findLastDeliveredAtByEndpointIds(ids).stream()
                .collect(Collectors.toMap(EndpointLastDelivery::getEndpointId,
                        l -> WebhookInstants.toInstant(l.getLastDeliveredAt())));
        return entities.stream()
                .map(e -> toResponse(e, eventTypes.getOrDefault(e.getId(), List.of()),
                        lastDeliveredAt.get(e.getId())))
                .toList();
    }

    /**
     * エンティティをレスポンスDTOに変換する（signingSecretなし）。
     */
    private WebhookEndpointResponse toResponse(
            WebhookEndpointEntity e, List<String> eventTypes, Instant lastDeliveredAt) {
        return new WebhookEndpointResponse(
                e.getId(),
                e.getScopeType(),
                e.getScopeId(),
                e.getName(),
                e.getUrl(),
                e.isActive(),
                null, // description はエンティティにdescriptionフィールドがないため null
                e.getTimeoutMs(),
                eventTypes,
                lastDeliveredAt,
                e.getConsecutiveFailureCount(),
                e.getCreatedAt()
        );
    }

    /**
     * エンティティを作成レスポンスDTOに変換する（signingSecret含む）。
     */
    private WebhookEndpointCreatedResponse toCreatedResponse(WebhookEndpointEntity e, List<String> eventTypes, String signingSecret) {
        return new WebhookEndpointCreatedResponse(
                e.getId(),
                e.getScopeType(),
                e.getScopeId(),
                e.getName(),
                e.getUrl(),
                e.isActive(),
                null,
                e.getTimeoutMs(),
                eventTypes,
                e.getCreatedAt(),
                signingSecret
        );
    }
}
