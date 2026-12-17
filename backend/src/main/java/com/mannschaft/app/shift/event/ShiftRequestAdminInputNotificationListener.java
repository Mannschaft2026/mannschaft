package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * シフト管理者がメンバーのシフト希望を入力・変更・削除したとき、希望の持ち主（本人）へ通知する（CMP-261204-2259）。
 *
 * <p>業務トランザクションの commit 後（{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で発火する。
 * 配送の失敗は業務の確定結果を巻き込まない（{@link ShiftChangeRequestNotificationListener} と同型）。</p>
 *
 * <ul>
 *   <li>種別: {@value #TYPE}（新規入力・変更・削除で文言だけを変える）</li>
 *   <li>宛先: 希望の持ち主だけ。操作した管理者が持ち主と同じ（自分の希望）なら送らない
 *       （本人の操作は管理者入力の経路を通らないので通常は起きない）。</li>
 *   <li>遷移先: {@code /my/shifts}（本人の希望一覧。管理者入力の印を表示する FE の実在ルート）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftRequestAdminInputNotificationListener {

    static final String TYPE = "SHIFT_REQUEST_ADMIN_INPUT";
    static final String SOURCE_TYPE = "SHIFT_REQUEST";
    /** 本人の希望一覧（FE の {@code pages/my/shifts.vue}）。 */
    static final String ACTION_URL = "/my/shifts";

    private final NotificationDeliveryRunner notificationDeliveryRunner;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;
    private final NameResolverService nameResolverService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = {"FEATURE_SHIFT_ENABLED"},
            reason = "シフトは棚卸し台帳で beta=停止・gate_key=FEATURE_SHIFT_ENABLED を持つ隔離対象であり、"
                    + "機能停止中に管理者入力の通知だけが本人へ飛ぶことを避ける。希望の入力自体は確定済みで、"
                    + "ドロップされるのは通知だけであるため整合性は壊れない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAdminInput(ShiftRequestAdminInputEvent event) {
        Long recipient = event.targetUserId();
        if (recipient == null || Objects.equals(recipient, event.actorUserId())) {
            return;
        }
        String keyBase = "notification.shift.requestAdminInput." + switch (event.action()) {
            case CREATED -> "created";
            case UPDATED -> "updated";
            case DELETED -> "deleted";
        };
        try {
            Locale locale = Locale.forLanguageTag(resolveLocale(recipient));
            String actorName = actorName(event.actorUserId());
            String date = event.slotDate() == null ? "" : event.slotDate().toString();
            NotificationDeliveryRequest request = new NotificationDeliveryRequest(
                    recipient, TYPE, NotificationPriority.NORMAL,
                    msg(keyBase + ".title", locale),
                    msg(keyBase + ".body", locale,
                            actorName != null ? actorName
                                    : msg("notification.shift.requestAdminInput.unknownActor", locale),
                            date),
                    SOURCE_TYPE, event.requestId(), NotificationScopeType.TEAM, event.teamId(),
                    ACTION_URL, event.actorUserId());
            if (notificationDeliveryRunner.sendOne(request) == NotificationDeliveryResult.VISIBILITY_DENIED) {
                log.warn("管理者入力の通知が visibility deny によりスキップされました: recipientUserId={}, requestId={}",
                        recipient, event.requestId());
            }
        } catch (Exception e) {
            log.error("管理者入力の通知の配送に失敗しました: recipientUserId={}, requestId={}, action={}",
                    recipient, event.requestId(), event.action(), e);
        }
    }

    private String resolveLocale(Long recipient) {
        try {
            Map<Long, String> locales = userLocaleCache.getLocales(List.of(recipient));
            return locales.getOrDefault(recipient, "ja");
        } catch (Exception e) {
            log.warn("管理者入力の通知の locale 解決に失敗（既定 locale で継続）: recipientUserId={}, error={}",
                    recipient, e.getMessage());
            return "ja";
        }
    }

    /** 操作した管理者の表示名。解決できない（退会者等）場合は null。 */
    private String actorName(Long actorUserId) {
        try {
            return nameResolverService.resolveUserDisplayNames(List.of(actorUserId)).get(actorUserId);
        } catch (Exception e) {
            log.warn("管理者入力の通知の操作者名の解決に失敗（匿名の文言で継続）: actorUserId={}, error={}",
                    actorUserId, e.getMessage());
            return null;
        }
    }

    private String msg(String key, Locale locale, Object... args) {
        return messageSource.getMessage(key, args.length == 0 ? null : args, key, locale);
    }
}
