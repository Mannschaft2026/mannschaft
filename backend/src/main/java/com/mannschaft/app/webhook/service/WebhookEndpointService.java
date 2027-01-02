package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import com.mannschaft.app.webhook.WebhookErrorCode;
import com.mannschaft.app.webhook.WebhookEventType;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.entity.WebhookEventSubscriptionEntity;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository.EndpointLastDelivery;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository.EndpointTarget;
import com.mannschaft.app.webhook.repository.WebhookEventSubscriptionRepository;
import com.mannschaft.app.webhook.repository.WebhookScopeLockRepository;
import com.mannschaft.app.webhook.util.SsrfGuard;
import com.mannschaft.app.webhook.util.WebhookInstants;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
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
    private final WebhookDeliveryQueueRepository deliveryQueueRepository;
    private final SsrfGuard ssrfGuard;
    private final AccessControlService accessControlService;
    private final WebhookScopeLockRepository scopeLockRepository;

    // ========================================
    // DTOクラス定義
    // ========================================

    /**
     * Webhookエンドポイント作成リクエストDTO。deliveryFormat を省略すると GENERIC になる。
     */
    public record CreateWebhookEndpointRequest(
            String scopeType,
            Long scopeId,
            @NotNull @Pattern(regexp = WebhookInputLimits.NOT_BLANK, message = "名前を空にすることはできません")
            @Size(max = WebhookInputLimits.NAME_MAX) String name,
            @Size(max = WebhookInputLimits.URL_MAX) String url,
            String description,
            @Min(1000) @Max(30000) Integer timeoutMs,
            List<String> eventTypes,
            WebhookDeliveryFormat deliveryFormat
    ) {}

    /**
     * Webhookエンドポイント更新リクエストDTO。
     * nullフィールドは変更なしとして扱う。
     */
    public record UpdateWebhookEndpointRequest(
            @Pattern(regexp = WebhookInputLimits.NOT_BLANK, message = "名前を空にすることはできません")
            @Size(max = WebhookInputLimits.NAME_MAX) String name,
            @Size(max = WebhookInputLimits.URL_MAX) String url,
            String description,
            @Min(1000) @Max(30000) Integer timeoutMs,
            Boolean isActive,
            List<String> eventTypes,
            WebhookDeliveryFormat deliveryFormat
    ) {}

    /**
     * WebhookエンドポイントレスポンスDTO（signingSecretを含まない）。
     *
     * @param lastDeliveredAt 最新の配信ログの作成日時（成否は問わない）。配信ログが無ければ null
     * @param failureCount    連続失敗回数
     * @param autoDisabledAt  失敗の連続で自動停止した日時。自動停止していなければ null
     * @param deliveryFormat  本文の形式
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
            Instant autoDisabledAt,
            WebhookDeliveryFormat deliveryFormat,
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
            WebhookDeliveryFormat deliveryFormat,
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
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResponse<WebhookEndpointCreatedResponse> createEndpoint(Long createdBy, CreateWebhookEndpointRequest req) {
        // 認可: 作成先スコープの ADMIN 本人のみ作成可能
        WebhookScopeTypes.requireValidInput(req.scopeType(), req.scopeId());
        accessControlService.checkScopeAdminOnly(createdBy, req.scopeId(), req.scopeType());

        List<String> eventTypes = req.eventTypes() != null
                ? selectableEventTypes(req.scopeType(), req.eventTypes(), Set.of()) : List.of();

        // SSRF対策: URLを検証
        validateUrl(req.url());

        // 上限まで残りわずかなときに作成が重なっても超えないよう、数える前にスコープを占有する
        if (!scopeLockRepository.lockUntilTransactionEnds(req.scopeType(), req.scopeId())) {
            throw new BusinessException(CommonErrorCode.COMMON_003);
        }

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
                .deliveryFormat(req.deliveryFormat() != null ? req.deliveryFormat() : WebhookDeliveryFormat.GENERIC)
                .createdBy(createdBy)
                .build();

        WebhookEndpointEntity saved = endpointRepository.save(entity);

        // 購読イベントを保存
        saveSubscriptions(saved.getId(), eventTypes);

        // 宛先の URL は秘密情報を含みうる（Slack の Incoming Webhook など）ので、ログに出さない
        log.info("Webhookエンドポイント作成: id={}, scope={}/{}", saved.getId(), req.scopeType(), req.scopeId());

        // signingSecretを作成時のみ含める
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
        WebhookScopeTypes.requireValidStored(entity.getScopeType());
        accessControlService.checkScopeAdminOnly(actorUserId, entity.getScopeId(), entity.getScopeType());

        return ApiResponse.of(toResponses(List.of(entity)).getFirst());
    }

    /**
     * スコープに紐づくWebhookエンドポイント一覧を取得する。無効・自動停止の宛先も含み、削除済みだけを除く。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @return エンドポイント一覧
     */
    public ApiResponse<List<WebhookEndpointResponse>> listEndpoints(Long actorUserId, String scopeType, Long scopeId) {
        // 認可: 一覧取得先スコープの ADMIN 本人のみ閲覧可能（クエリ引数のscopeがそのまま照会対象）
        WebhookScopeTypes.requireValidInput(scopeType);
        accessControlService.checkScopeAdminOnly(actorUserId, scopeId, scopeType);

        List<WebhookEndpointEntity> entities =
                endpointRepository.findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderById(scopeType, scopeId).stream()
                        // DB の照合は完全一致でないので、保存済みの表記の違う行を除く
                        .filter(e -> scopeType.equals(e.getScopeType()))
                        .toList();
        return ApiResponse.of(toResponses(entities));
    }

    /**
     * Webhookエンドポイントを更新する。
     * <ul>
     *   <li>URL変更時はSSRFガードで再検証</li>
     *   <li>eventTypesが渡された場合は購読を差分更新（空配列は全解除、nullは変更なし）。
     *       既に購読している廃止種別が送り返されたら、エラーにせず購読から外す</li>
     *   <li>isActive=true は無効な宛先を再開し、失敗回数と自動停止の日時を消す</li>
     *   <li>isActive=false は有効な宛先を一時停止し、送信待ちの配信を送らずに FAILED にする（自動停止の日時は付けない）</li>
     *   <li>deliveryFormat の変更は、変更後に送るすべての配信（変更前の出来事の再送も含む）に効く</li>
     * </ul>
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param id          エンドポイントID
     * @param req         更新リクエスト
     * @return 更新後エンドポイント情報
     */
    // READ_COMMITTED: 行ロックを待った後に、先行する更新が commit した購読を読むため
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResponse<WebhookEndpointResponse> updateEndpoint(Long actorUserId, Long id, UpdateWebhookEndpointRequest req) {
        // ★BOLA対策: pathのidから対象を先に引き、対象由来のscopeで認可する
        EndpointTarget target = findTargetOrThrow(id);
        WebhookScopeTypes.requireValidStored(target.getScopeType());
        accessControlService.checkScopeAdminOnly(actorUserId, target.getScopeId(), target.getScopeType());

        // URL変更時はSSRFガードで再検証（名前解決を待つ間に行ロックを持たないよう、ロックより先に行う）
        if (req.url() != null && !req.url().equals(target.getUrl())) {
            validateUrl(req.url());
        }

        WebhookEndpointEntity entity = lockEndpointOrThrow(id);
        if (req.eventTypes() != null) {
            syncSubscriptions(entity, req.eventTypes());
        }

        // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
        // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
        entity.applyUpdate(
                req.name() != null ? req.name() : entity.getName(),
                req.url() != null ? req.url() : entity.getUrl(),
                req.timeoutMs() != null ? req.timeoutMs() : entity.getTimeoutMs(),
                req.deliveryFormat() != null ? req.deliveryFormat() : entity.getDeliveryFormat()
        );
        if (req.isActive() != null && req.isActive() != entity.isActive()) {
            if (req.isActive()) {
                entity.activate();
            } else {
                entity.deactivate();
            }
            // 止める前の分を、再開した後に送らない。停止と入れ違いに記録された行があるので、再開のときにも行う。
            // ロックの順は「宛先 → 配信ログ」（WebhookDeliveryStore と同じ）
            deliveryQueueRepository.discardWaiting(id, WebhookDeliveryFailure.ENDPOINT_STOPPED.name(), Instant.now());
        }

        log.info("Webhookエンドポイント更新: id={}", id);
        return ApiResponse.of(toResponses(List.of(entity)).getFirst());
    }

    /**
     * Webhookエンドポイントを論理削除する。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param id          エンドポイントID
     */
    @Transactional
    public void deleteEndpoint(Long actorUserId, Long id) {
        // ★BOLA対策: pathのidから対象を先に引き、対象由来のscopeで認可する
        EndpointTarget target = findTargetOrThrow(id);
        WebhookScopeTypes.requireValidStored(target.getScopeType());
        accessControlService.checkScopeAdminOnly(actorUserId, target.getScopeId(), target.getScopeType());

        lockEndpointOrThrow(id).softDelete();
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

    private EndpointTarget findTargetOrThrow(Long id) {
        return endpointRepository.findTargetById(id)
                .orElseThrow(() -> new BusinessException(WebhookErrorCode.WEBHOOK_001));
    }

    private WebhookEndpointEntity lockEndpointOrThrow(Long id) {
        return endpointRepository.findByIdForUpdate(id)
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
     * 指定された種別から、重複を除いた今も使える種別を返す。使えない種別が混ざっていれば WEBHOOK_016 例外。
     * ただし既に購読しているもの（廃止種別）は、古い画面が送り返したものとみなして黙って除く。
     */
    private List<String> selectableEventTypes(String scopeType, List<String> requested, Set<String> subscribed) {
        Set<String> selectable = new LinkedHashSet<>();
        for (String eventType : requested) {
            if (isSelectable(scopeType, eventType)) {
                selectable.add(eventType);
            } else if (eventType == null || !subscribed.contains(eventType)) {
                throw new BusinessException(WebhookErrorCode.WEBHOOK_016);
            }
        }
        return List.copyOf(selectable);
    }

    private static boolean isSelectable(String scopeType, String eventType) {
        return WebhookEventType.fromKey(scopeType, eventType).isPresent();
    }

    /**
     * 購読イベント種別リストをWebhookEventSubscriptionEntityとして保存する。
     */
    private void saveSubscriptions(Long endpointId, Collection<String> eventTypes) {
        List<WebhookEventSubscriptionEntity> subscriptions = eventTypes.stream()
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
    private void syncSubscriptions(WebhookEndpointEntity endpoint, List<String> eventTypes) {
        List<WebhookEventSubscriptionEntity> existing = subscriptionRepository.findByEndpointId(endpoint.getId());
        Set<String> subscribed = existing.stream()
                .map(WebhookEventSubscriptionEntity::getEventType)
                .collect(Collectors.toSet());
        Set<String> requested = new LinkedHashSet<>(
                selectableEventTypes(endpoint.getScopeType(), eventTypes, subscribed));

        subscriptionRepository.deleteAll(existing.stream()
                .filter(s -> !requested.contains(s.getEventType()))
                .toList());

        existing.forEach(s -> requested.remove(s.getEventType()));
        saveSubscriptions(endpoint.getId(), requested);
    }

    /**
     * エンティティ一覧をレスポンスDTOに変換する。購読と最終配信日時はエンドポイント数によらず
     * それぞれ1回の問い合わせでまとめて取得する。廃止種別の購読行は DB に残っていても返さない。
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
            WebhookEndpointEntity e, List<String> subscribed, Instant lastDeliveredAt) {
        List<String> eventTypes = subscribed.stream()
                .filter(eventType -> isSelectable(e.getScopeType(), eventType))
                .toList();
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
                e.getAutoDisabledAt(),
                e.getDeliveryFormat(),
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
                e.getDeliveryFormat(),
                e.getCreatedAt(),
                signingSecret
        );
    }
}
