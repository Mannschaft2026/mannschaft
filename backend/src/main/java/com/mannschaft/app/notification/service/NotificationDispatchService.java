package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.NotificationSourceTypeMapper;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.notification.NotificationMapper;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.dto.NotificationResponse;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.MandatoryNotificationTypes;
import com.mannschaft.app.notification.entity.NotificationPreferenceEntity;
import com.mannschaft.app.notification.entity.NotificationTypePreferenceEntity;
import com.mannschaft.app.notification.entity.PushSubscriptionEntity;
import com.mannschaft.app.notification.repository.NotificationPreferenceRepository;
import com.mannschaft.app.notification.repository.NotificationTypePreferenceRepository;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 通知配信サービス。通知の実際の送信処理（WebSocket・PWA Push等）を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationDispatchService {

    private final PushSubscriptionService pushSubscriptionService;
    private final NotificationPreferenceService preferenceService;
    private final SimpMessagingTemplate messagingTemplate;
    private final NotificationMapper notificationMapper;
    private final WebPushService webPushService;

    /**
     * Web Push のペイロード（設計書 F04.3「Push ペイロード」の形）を組み立てる。
     * WebSocket の {@link NotificationResponse} とは別契約（CMP-261029-0620）。
     */
    private final WebPushPayloadFactory webPushPayloadFactory;

    /**
     * fan-out 抜本改修 P1: チャンク配信（{@link #dispatchBatch}）の設定/種別/購読を
     * <b>チャンク単位で一括先読み</b>するためのリポジトリ群。受信者ごと 3 クエリの N+1 を
     * O(チャンク数) に畳む（AC-10）。単発配信（{@link #dispatch}）は従来どおり
     * {@link NotificationPreferenceService} / {@link PushSubscriptionService} を用いる。
     */
    private final NotificationPreferenceRepository preferenceRepository;
    private final NotificationTypePreferenceRepository typePreferenceRepository;
    private final PushSubscriptionRepository pushSubscriptionRepository;

    /**
     * F00 Phase F セキュリティ漏れ修正で導入。配信直前の二重防御として
     * 受信者がソースコンテンツを閲覧可能かを再確認する。
     * {@link NotificationService} 側で既にガード済だが、外部から
     * 直接 {@link #dispatch} を呼ぶ経路 (DB から復元した古い通知の再送等) でも
     * 漏れなくガードするための fail-safe。
     *
     * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §11.1 / §13.5。
     */
    private final ContentVisibilityChecker visibilityChecker;
    private final com.mannschaft.app.moduleevent.api.ModuleEventNoticeOutboxApi moduleEventNotices;

    /**
     * CMP-261124-0159 PR-N（F00 §20.3.1・§20.5.5 の {@code /user/queue/notifications}）: 送り元が非公開チームで、受信者が
     * そのチームの正式メンバー以上でない通知は、WebSocket・Web Push のどちらへも送出しない。受信者（本人以外の宛先）の
     * 資格判定なので区分 (b)（SYSTEM_ADMIN の免除なし）。一覧からも同じ条件で外れる（{@code NotificationRepository#TEAM_CONTENT_CAP}）。
     */
    private final com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 通知を配信する。ユーザーの設定を確認し、有効なチャネルに送信する。
     * 確認通知（CONFIRMABLE_NOTIFICATION*）は opt-out 設定を無視して強制配信する。
     *
     * <p>F00 Phase F: 配信直前にも visibility ガードを行い、Resolver 配備済の
     * sourceType に対しては受信者の閲覧可否を確認してから送信する。
     *
     * <p><b>Issue #2953: プールは {@code notification-dispatch-pool} に固定する（executor 無指定にしない）。</b>
     * 無指定だと {@code @Primary} の {@code event-pool} に載り、{@code AFTER_COMMIT + @Async("event-pool")} の
     * 配送リスナー →
     * {@link NotificationDeliveryRunner#sendOne}（{@code REQUIRES_NEW}）→ 本メソッド、という経路で
     * <b>呼び出し元と同じプールへの自己投入</b>になる。飽和すると既定 AbortPolicy の
     * {@code RejectedExecutionException} が {@code sendOne} の {@code REQUIRES_NEW} を巻き戻し、
     * 作成済みの通知行ごと消える。専用プール（CallerRuns）に固定することで、
     * 自己投入と拒否によるロールバックの双方を構造的に断つ。</p>
     */
    @Async("notification-dispatch-pool")
    public void dispatch(NotificationEntity notification) {
        if (notification == null) {
            return;
        }
        Long userId = notification.getUserId();

        // ----------------------------------------------------------------
        // F00 Phase F: 配信前 visibility ガード (二重防御 §11.1)
        // ----------------------------------------------------------------
        if (!isAccessibleForRecipient(notification)) {
            log.warn("通知配信スキップ (visibility deny): userId={}, type={}, sourceType={}, sourceId={}",
                    userId, notification.getNotificationType(),
                    notification.getSourceType(), notification.getSourceId());
            return;
        }

        // 送り元が非公開チームで受信者が正式メンバー未満なら送出しない（確認通知の強制配信より先に判定する）
        if (isBeyondTeamContentCap(notification)) {
            log.info("通知配信スキップ (親チーム上限): userId={}, type={}, teamId={}",
                    userId, notification.getNotificationType(), notification.getScopeId());
            return;
        }

        // 確認通知（CONFIRMABLE_NOTIFICATION*）・サポート閲覧の本人通知は強制配信のため opt-out チェックをスキップ
        if (isConfirmableNotification(notification.getNotificationType())) {
            log.debug("確認通知は強制配信（opt-out スキップ）: userId={}, type={}",
                    userId, notification.getNotificationType());
            sendViaWebSocket(notification);
            sendViaPush(notification);
            return;
        }

        // スコープ別の通知設定を確認
        boolean scopeEnabled = preferenceService.isNotificationEnabled(
                userId, notification.getScopeType().name(), notification.getScopeId());
        if (!scopeEnabled) {
            log.debug("通知スキップ(スコープ無効): userId={}, scopeType={}, scopeId={}",
                    userId, notification.getScopeType(), notification.getScopeId());
            return;
        }

        // 通知種別の設定を確認
        boolean typeEnabled = preferenceService.isTypeEnabled(userId, notification.getNotificationType());
        if (!typeEnabled) {
            log.debug("通知スキップ(種別無効): userId={}, type={}", userId, notification.getNotificationType());
            return;
        }

        // WebSocket送信
        sendViaWebSocket(notification);

        // PWA Push送信
        sendViaPush(notification);
    }

    /**
     * 受信者チャンクをまとめて配信する（fan-out 抜本改修 P1・専用プール {@code notification-fanout-pool}）。
     *
     * <p>{@link #dispatch} が通知 1 件ごとに設定/種別/購読の 3 クエリを引く（受信者数に線形な N+1）のに対し、
     * 本メソッドは<b>チャンク単位で 3 クエリを一括先読み</b>して {@code Map} 化し、各受信者の配信可否を
     * メモリ参照で判定する（AC-10: 発行クエリ数を O(チャンク数) に）。判定ロジック（visibility 二重防御・
     * 確認通知の強制配信・スコープ/種別の opt-out）は {@link #dispatch} と同一に保つ。</p>
     *
     * <p>チャンクは fan-out 由来のため {@code scopeType}/{@code scopeId}/{@code notificationType} が一様である
     * 前提で先読みキーを組む（{@code notifyAllPreAuthorized} が同一パラメータで生成する）。万一混在しても、
     * 先読みに載らない設定は「行なし＝既定 ON / enum 既定値」として補完され、単発 {@link #dispatch} と
     * 同じ既定に収束する。</p>
     *
     * <p>本メソッドは専用プール {@code notification-fanout-pool} 上で非同期実行される。
     * バルク INSERT で JPA を迂回した通知は id を持たない（P1 では生成キー未使用）ため、
     * WebSocket/Push ペイロードは id 以外の内容で構成される（一覧 REST は DB の id 付きで取得される）。</p>
     *
     * @param chunk 同一 fan-out で生成された受信者チャンク（各 {@link NotificationEntity} は user_id 以外が一様）
     */
    @Async("notification-fanout-pool")
    public void dispatchBatch(List<NotificationEntity> chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        List<Long> userIds = chunk.stream()
                .map(NotificationEntity::getUserId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (userIds.isEmpty()) {
            return;
        }

        NotificationEntity sample = chunk.get(0);
        String scopeType = sample.getScopeType().name();
        Long scopeId = sample.getScopeId();
        String type = sample.getNotificationType();

        // --- チャンク一括先読み（受信者ごと 3 クエリ N+1 → 3 クエリ／チャンク）---
        Map<Long, Boolean> scopeEnabledMap = new HashMap<>();
        for (NotificationPreferenceEntity p : preferenceRepository.findForDispatchBatch(userIds, scopeType, scopeId)) {
            scopeEnabledMap.put(p.getUserId(), Boolean.TRUE.equals(p.getIsEnabled()));
        }
        Map<Long, Boolean> typeEnabledMap = new HashMap<>();
        for (NotificationTypePreferenceEntity t : typePreferenceRepository.findByUserIdInAndNotificationType(userIds, type)) {
            typeEnabledMap.put(t.getUserId(), Boolean.TRUE.equals(t.getIsEnabled()));
        }
        Map<Long, List<PushSubscriptionEntity>> subsMap = pushSubscriptionRepository.findByUserIdIn(userIds).stream()
                .collect(Collectors.groupingBy(PushSubscriptionEntity::getUserId));
        // CMP-261124-0159 PR-N: 送り元が非公開チームなら、正式メンバー以上でない受信者をチャンク単位で一括判定して外す
        // （区分 (b)。問い合わせは人数に比例しない。公開側のチーム・TEAM 以外は空集合）
        Set<Long> beyondCap = sample.getScopeType() == NotificationScopeType.TEAM
                ? scopeContentAccessGate.findUserIdsBeyondTeamContentCap(scopeId, userIds)
                : Set.of();

        // 行が無い受信者の種別既定値（DAILY_DIGEST のみ false 等）。isTypeEnabled と同一の既定。
        boolean typeDefaultEnabled = NotificationType.fromValue(type)
                .map(NotificationType::isDefaultEnabled)
                .orElse(true);

        int delivered = 0;
        for (NotificationEntity n : chunk) {
            try {
                if (isOutsideChunkTeamCap(n, sample, beyondCap)) {
                    log.info("チャンク配信スキップ (親チーム上限): userId={}, type={}, teamId={}",
                            n.getUserId(), n.getNotificationType(), n.getScopeId());
                    continue;
                }
                if (dispatchFromPrefetched(n, scopeEnabledMap, typeEnabledMap, subsMap, typeDefaultEnabled)) {
                    delivered++;
                }
            } catch (Exception e) {
                log.warn("チャンク配信失敗（継続）: userId={}, type={}, error={}",
                        n.getUserId(), n.getNotificationType(), e.getMessage());
            }
        }
        log.debug("チャンク配信完了: type={}, scopeType={}, chunkSize={}, delivered={}",
                type, scopeType, chunk.size(), delivered);
    }

    /** 確定済みの自動リマインドの WebSocket 用スナップショット。 */
    public record ReminderWebSocketMessage(ReminderPushNotification notification) {
        public static ReminderWebSocketMessage from(NotificationEntity notification) {
            return new ReminderWebSocketMessage(ReminderPushNotification.from(notification));
        }
    }

    /** 自動リマインドの本文と受信者情報。受信箱から読み取った値で構成する。 */
    public record ReminderPushNotification(Long id, Long userId, String notificationType,
                                           NotificationPriority priority, String title, String body,
                                           String sourceType, Long sourceId, NotificationScopeType scopeType,
                                           Long scopeId, String actionUrl, Boolean isRead, OffsetDateTime createdAt) {
        public static ReminderPushNotification from(NotificationEntity n) {
            return new ReminderPushNotification(n.getId(), n.getUserId(), n.getNotificationType(),
                    n.getPriority(), n.getTitle(), n.getBody(), n.getSourceType(), n.getSourceId(),
                    n.getScopeType(), n.getScopeId(), n.getActionUrl(), n.getIsRead(),
                    n.getCreatedAt() == null ? null : n.getCreatedAt()
                            .atZone(UserZoneLocalDateTimeParser.SERVER_ZONE)
                            .toOffsetDateTime());
        }

        // 既存の経路と同じマッパー・ペイロード生成を使うための非永続スナップショット。
        private NotificationEntity toNotificationSnapshot() {
            return NotificationEntity.builder()
                    .id(id).userId(userId).notificationType(notificationType).priority(priority)
                    .title(title).body(body).sourceType(sourceType).sourceId(sourceId)
                    .scopeType(scopeType).scopeId(scopeId).actionUrl(actionUrl).isRead(isRead)
                    .createdAt(createdAt == null ? null : createdAt.toLocalDateTime()).build();
        }

        @Override
        public String toString() {
            return "ReminderPushNotification[id=" + id + "]";
        }
    }

    /** 送信時に確認済みの購読情報。鍵とエンドポイントをログに出さない。 */
    public record ReminderPushSubscription(Long id, Long userId, String endpoint, String p256dhKey, String authKey) {
        public static ReminderPushSubscription from(PushSubscriptionEntity subscription) {
            return new ReminderPushSubscription(subscription.getId(), subscription.getUserId(),
                    subscription.getEndpoint(), subscription.getP256dhKey(), subscription.getAuthKey());
        }

        private PushSubscriptionEntity toSubscriptionSnapshot() {
            return PushSubscriptionEntity.builder().id(id).userId(userId).endpoint(endpoint)
                    .p256dhKey(p256dhKey).authKey(authKey).build();
        }

        @Override
        public String toString() {
            return "ReminderPushSubscription[id=" + id + "]";
        }
    }

    /**
     * 確定済みの自動リマインドを WebSocket へ通知する。
     * プッシュは同じ取引で作成された送信予約から処理するため、ここでは購読を取得しない。
     */
    @Async("notification-fanout-pool")
    public void dispatchReminderWebSocketBatch(List<ReminderWebSocketMessage> chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        ReminderPushNotification first = chunk.getFirst().notification();
        NotificationEntity sample = first.toNotificationSnapshot();
        Set<Long> beyondCap = first.scopeType() == NotificationScopeType.TEAM
                ? scopeContentAccessGate.findUserIdsBeyondTeamContentCap(first.scopeId(), chunk.stream()
                        .map(message -> message.notification().userId()).distinct().toList())
                : Set.of();
        for (ReminderWebSocketMessage message : chunk) {
            NotificationEntity reminder = message.notification().toNotificationSnapshot();
            try {
                if (!isOutsideChunkTeamCap(reminder, sample, beyondCap) && isAccessibleForRecipient(reminder)) {
                    sendViaWebSocket(reminder);
                }
            } catch (RuntimeException failure) {
                log.warn("リマインドのWebSocket配信判定に失敗: notificationId={}", reminder.getId(), failure);
            }
        }
    }

    /**
     * 送信予約ワーカーが現在の受信資格と既読を照合したあとに、指定された一購読に送信する。
     * 購読先の所有者は送出境界でも照合する。
     */
    public WebPushService.PushAttempt sendReminderPushOnce(
            ReminderPushNotification notification, ReminderPushSubscription subscription) {
        if (notification.userId() == null || !notification.userId().equals(subscription.userId())) {
            log.warn("購読先の所有者不一致でリマインドのWebPushを抑止: notificationId={}, subscriptionId={}",
                    notification.id(), subscription.id());
            return new WebPushService.PushAttempt(WebPushService.PushStatus.PERMANENT_FAILURE, null);
        }
        return webPushService.sendPushOnce(subscription.toSubscriptionSnapshot(),
                webPushPayloadFactory.build(notification.toNotificationSnapshot()));
    }

    /**
     * 先読み済みの設定/種別/購読 Map を用いて 1 件を配信する（{@link #dispatchBatch} のループ本体）。
     * 判定順序・分岐は {@link #dispatch} と同一（visibility → 確認通知強制 → スコープ → 種別）。
     *
     * @return WebSocket/Push いずれかを送出したら true（opt-out/visibility deny で抑制したら false）
     */
    private boolean dispatchFromPrefetched(NotificationEntity notification,
                                           Map<Long, Boolean> scopeEnabledMap,
                                           Map<Long, Boolean> typeEnabledMap,
                                           Map<Long, List<PushSubscriptionEntity>> subsMap,
                                           boolean typeDefaultEnabled) {
        Long userId = notification.getUserId();

        // F00 Phase F: 配信前 visibility ガード（二重防御・単発 dispatch と同一）
        if (!isAccessibleForRecipient(notification)) {
            log.warn("通知配信スキップ (visibility deny): userId={}, type={}, sourceType={}, sourceId={}",
                    userId, notification.getNotificationType(),
                    notification.getSourceType(), notification.getSourceId());
            return false;
        }

        List<PushSubscriptionEntity> subscriptions = subsMap.getOrDefault(userId, List.of());

        // 確認通知は opt-out 無視で強制配信
        if (isConfirmableNotification(notification.getNotificationType())) {
            sendViaWebSocket(notification);
            sendViaPush(notification, subscriptions);
            return true;
        }

        // スコープ別 opt-out（先読み Map・行なしは既定 ON）
        if (!scopeEnabledMap.getOrDefault(userId, Boolean.TRUE)) {
            return false;
        }
        // 種別別 opt-out（先読み Map・行なしは enum 既定値）
        if (!typeEnabledMap.getOrDefault(userId, typeDefaultEnabled)) {
            return false;
        }

        sendViaWebSocket(notification);
        sendViaPush(notification, subscriptions);
        return true;
    }

    /**
     * 配信対象通知に対する受信者の閲覧可否を判定する (F00 Phase F)。
     *
     * <p>fail-soft: {@code sourceType} が {@link ReferenceType} に解決できない、
     * または {@code sourceId} が null の通知は判定対象外として true を返す。
     *
     * @param notification 配信対象通知
     * @return アクセス可能または判定対象外なら true
     */
    private boolean isAccessibleForRecipient(NotificationEntity notification) {
        if (RecruitmentWaiverNotificationSourceGuard.applies(
                notification.getNotificationType(), notification.getSourceType())) {
            return RecruitmentWaiverNotificationSourceGuard.canView(visibilityChecker,
                    notification.getNotificationType(), notification.getSourceType(), notification.getSourceId(),
                    notification.getUserId(), notification.getScopeType(), notification.getScopeId(),
                    notification.getActionUrl());
        }
        // M通知は未解決sourceを許可する既存互換分岐より先に、公開窓口で現在判定する。
        if ("MODULE_EVENT_NOTICE".equals(notification.getSourceType())) {
            if (notification.getSourceId() == null || notification.getSourceId() <= 0
                    || notification.getUserId() == null || notification.getUserId() <= 0
                    || !"MODULE_EVENT_NOTICE".equals(notification.getNotificationType())) return false;
            try {
                var descriptor = moduleEventNotices.readDescriptor(notification.getSourceId());
                if (descriptor.isEmpty()) return false;
                var impact = descriptor.get().getImpact();
                if (notification.getScopeType() == null
                        || !notification.getScopeType().name().equals(impact.getScopeType().name())
                        || !Objects.equals(notification.getScopeId(), impact.getScopeId())
                        || !Objects.equals(notification.getOrganizationId(), impact.getOrganizationId())
                        || notification.getActorId() != null || notification.getActionUrl() != null) return false;
                return moduleEventNotices.eligibleRecipients(notification.getSourceId(), List.of(notification.getUserId()))
                        .map(recipients -> recipients.stream().anyMatch(r -> notification.getUserId().equals(r.getUserId())))
                        .orElse(false);
            } catch (RuntimeException unresolved) {
                // fail-closed を維持しつつ、配送判定の障害を握りつぶさず記録する（PII は出さない）。
                log.warn("M通知の配送判定に失敗したため配送しない (fail-closed): notificationId={}, sourceId={}, userId={}",
                        notification.getId(), notification.getSourceId(), notification.getUserId(), unresolved);
                return false;
            }
        }
        Long sourceId = notification.getSourceId();
        if (sourceId == null) {
            return true;
        }
        Optional<ReferenceType> refType =
                NotificationSourceTypeMapper.resolve(notification.getSourceType());
        if (refType.isEmpty()) {
            return true;
        }
        return visibilityChecker.canView(refType.get(), sourceId, notification.getUserId());
    }

    /**
     * 送り元が非公開チームで、受信者がそのチームの正式メンバー以上でないか（CMP-261124-0159 PR-N。区分 (b)）。
     * 公開側のチーム・TEAM 以外のスコープは false（従来どおり送る）。
     */
    private boolean isBeyondTeamContentCap(NotificationEntity notification) {
        if (notification.getScopeType() != NotificationScopeType.TEAM || notification.getScopeId() == null) {
            return false;
        }
        return scopeContentAccessGate.isBeyondTeamContentCap(notification.getUserId(), notification.getScopeId(), "TEAM");
    }

    /**
     * チャンク配信で、受信者が親チーム上限の外か（CMP-261124-0159 PR-N）。チャンクは送り元スコープが一様という契約で、
     * 判定はチャンク先頭の送り元で一括に済ませてある。契約に反して先頭と異なるチームの行が混ざっていたら、
     * 一括判定の対象外なので送らない側に倒す（fail-closed）。
     */
    private static boolean isOutsideChunkTeamCap(NotificationEntity n, NotificationEntity sample, Set<Long> beyondCap) {
        if (n.getScopeType() != NotificationScopeType.TEAM) {
            return false;
        }
        if (sample.getScopeType() != NotificationScopeType.TEAM || !Objects.equals(n.getScopeId(), sample.getScopeId())) {
            return true;
        }
        return beyondCap.contains(n.getUserId());
    }

    /**
     * opt-out を無視して強制配信する種別かどうかを判定する（{@link MandatoryNotificationTypes}）。
     * 確認通知（CONFIRMABLE_NOTIFICATION / _REMINDER_1 / _REMINDER_2 の前方一致）と、
     * F10.9 サポート閲覧の本人・保護者への通知（依頼・閲覧開始。安全上必須）が対象。
     */
    private boolean isConfirmableNotification(String notificationType) {
        return MandatoryNotificationTypes.isMandatory(notificationType);
    }

    /**
     * WebSocket (STOMP) 経由でリアルタイム通知を送信する。
     * クライアントは /user/{userId}/queue/notifications を購読する。
     */
    private void sendViaWebSocket(NotificationEntity notification) {
        try {
            NotificationResponse response = notificationMapper.toNotificationResponse(notification);
            messagingTemplate.convertAndSendToUser(
                    notification.getUserId().toString(),
                    "/queue/notifications",
                    response);
            log.debug("WebSocket通知送信: userId={}, notificationId={}",
                    notification.getUserId(), notification.getId());
        } catch (Exception e) {
            log.warn("WebSocket通知送信失敗: userId={}, error={}",
                    notification.getUserId(), e.getMessage());
        }
    }

    /**
     * PWA Push (Web Push API) 経由で通知を送信する。
     * VAPID署名によるHTTP Pushプロトコルを使用する。
     *
     * <p>F04.3: web-push-java ライブラリ（{@link WebPushService}）を使って
     * 各購読エンドポイントへ実際の HTTP Push を送信する。
     * 購読失効（410/404）時は {@link WebPushService} が自動で DB 削除を行う。
     *
     * <p>このメソッドは {@link #dispatch} から呼ばれる。{@code dispatch} 自体が
     * {@code @Async} で非同期実行されるため、このメソッドに {@code @Async} を付けると
     * 同一クラス内呼び出しで AOP プロキシが効かない問題が発生する。意図的に省略している。
     */
    private void sendViaPush(NotificationEntity notification) {
        sendViaPush(notification, pushSubscriptionService.listSubscriptions(notification.getUserId()));
    }

    /**
     * PWA Push を、<b>先読み済みの購読リスト</b>を使って送信する（{@link #dispatchBatch} 用）。
     * 単発 {@link #dispatch} 経路は購読を都度引く {@link #sendViaPush(NotificationEntity)} を用いる。
     */
    private void sendViaPush(NotificationEntity notification, List<PushSubscriptionEntity> subscriptions) {
        if (subscriptions == null || subscriptions.isEmpty()) {
            log.debug("プッシュ購読なし: userId={}", notification.getUserId());
            return;
        }

        // 配信1件につき1回だけ生成し、全購読へ同じ JSON を送る
        String jsonPayload = webPushPayloadFactory.build(notification);

        for (PushSubscriptionEntity subscription : subscriptions) {
            webPushService.sendPushNotification(subscription, jsonPayload);
        }
    }
}
