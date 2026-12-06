package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.todo.service.ShiftSlotWorkTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 公開済みシフトの割当の増減を、<b>本人にだけ</b>知らせる通知リスナー（CMP-261203-1214）。
 *
 * <ul>
 *   <li>追加（{@link ShiftAssignmentAddedEvent}）: 通知種別 {@code SHIFT_ASSIGNED}。追加された人だけ</li>
 *   <li>解除（{@link ShiftAssignmentRemovedEvent}）: 通知種別 {@code SHIFT_UNASSIGNED}。外された人だけ
 *       （マスター裁定: 外された人にも通知する）。割当解除の後始末（{@link ShiftAssignmentRemovedListener}）と同じ
 *       {@code AFTER_COMMIT} の契機で出す</li>
 * </ul>
 *
 * <p>チーム全員へのファンアウトは使わない（宛先は追加・解除された本人だけ）。次は通知しない:
 * シフト表が公開済み（PUBLISHED）でない（下書き・調整中・アーカイブ）、枠が削除済み、勤務が終わった枠
 * （終了判定は {@link ShiftSlotWorkTime#hasEnded}。生 SQL で時刻を比べない）。非同期で動く間に状況が変わった人
 * （追加後すぐ外された・外した後すぐ戻された）には送らない。</p>
 *
 * <p>配送は 1 人ずつ独立（{@link NotificationDeliveryRunner#sendOne}）。1 人の失敗は他の人を止めず、業務 TX は
 * コミット済みなので巻き戻らない。ToDo の整備（{@link ShiftAssignmentAddedListener}）とは別リスナーで、
 * どちらかの失敗がもう一方を止めない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftAssignmentNotificationListener {

    static final String TYPE_ASSIGNED = "SHIFT_ASSIGNED";
    static final String TYPE_UNASSIGNED = "SHIFT_UNASSIGNED";
    static final String SOURCE_TYPE = "SHIFT_SCHEDULE";

    /**
     * 通知の遷移先（自分のシフト）。
     *
     * <p>TODO(CMP-261203-1210): PR #5329 で新設中の {@code ShiftNotificationLinks#myShift()} がマージされたら、
     * 本定数を廃止してそちらを使う（遷移先の定義を 1 箇所に寄せる）。</p>
     */
    private static final String MY_SHIFT_LINK = "/my/shift";

    private final NotificationDeliveryRunner notificationDeliveryRunner;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;
    private final ShiftSlotRepository slotRepository;
    private final ShiftScheduleRepository scheduleRepository;
    private final Clock clock;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = {"FEATURE_SHIFT_ENABLED"},
            reason = "シフトは棚卸し台帳で beta=停止・gate_key=FEATURE_SHIFT_ENABLED を持つ隔離対象であり、"
                    + "機能停止中に割当追加の通知だけが本人へ飛ぶことを避ける。割当の変更自体は確定済みで、"
                    + "ドロップされるのは通知だけであるため整合性は壊れない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAssignmentAdded(ShiftAssignmentAddedEvent event) {
        notifyUsers(TYPE_ASSIGNED, "notification.shift.assigned", event.getScheduleId(), event.getTeamId(),
                event.getSlotId(), event.getUserIds(), event.getActorUserId(), true);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = {"FEATURE_SHIFT_ENABLED"},
            reason = "シフトは棚卸し台帳で beta=停止・gate_key=FEATURE_SHIFT_ENABLED を持つ隔離対象であり、"
                    + "機能停止中に割当解除の通知だけが本人へ飛ぶことを避ける。割当の解除と予算消化・ToDo の取消は"
                    + "ShiftAssignmentRemovedListener が常時実行で確定させるため、ドロップされるのは通知だけで整合性は壊れない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAssignmentRemoved(ShiftAssignmentRemovedEvent event) {
        notifyUsers(TYPE_UNASSIGNED, "notification.shift.unassigned", event.getScheduleId(), event.getTeamId(),
                event.getSlotId(), event.getUserIds(), event.getActorUserId(), false);
    }

    private void notifyUsers(String type, String messageKeyPrefix, Long scheduleId, Long teamId, Long slotId,
                             List<Long> userIds, Long actorUserId, boolean assigned) {
        try {
            ShiftSlotEntity slot = slotRepository.findById(slotId).filter(s -> s.getDeletedAt() == null).orElse(null);
            if (slot == null || !isPublished(scheduleId) || hasEnded(slot)) {
                return;
            }
            // 非同期で動く間に状況が変わった人には送らない（追加された人はいま割当にいる・外された人はいま割当にいない）
            List<Long> current = ShiftAssignedUserIds.parse(slot.getAssignedUserIds());
            List<Long> recipients = userIds.stream().distinct()
                    .filter(id -> assigned == current.contains(id)).toList();
            if (recipients.isEmpty()) {
                return;
            }
            deliver(type, messageKeyPrefix, scheduleId, teamId, slot, recipients, actorUserId);
        } catch (Exception e) {
            // 業務 TX はコミット済み。通知の失敗は握りつぶさずログに残す（再送はしない）。
            log.error("シフト割当通知に失敗: type={}, scheduleId={}, slotId={}, users={}",
                    type, scheduleId, slotId, userIds, e);
        }
    }

    private boolean isPublished(Long scheduleId) {
        return scheduleRepository.findById(scheduleId)
                .filter(s -> s.getDeletedAt() == null)
                .map(s -> s.getStatus() == ShiftScheduleStatus.PUBLISHED)
                .orElse(false);
    }

    private boolean hasEnded(ShiftSlotEntity slot) {
        LocalDateTime nowJst = LocalDateTime.now(clock.withZone(UserZoneLocalDateTimeParser.SERVER_ZONE));
        return ShiftSlotWorkTime.hasEnded(slot.getSlotDate(), slot.getEndTime(), slot.isEndsNextDay(), nowJst);
    }

    private void deliver(String type, String messageKeyPrefix, Long scheduleId, Long teamId, ShiftSlotEntity slot,
                         List<Long> recipients, Long actorUserId) {
        Map<Long, String> locales;
        try {
            locales = userLocaleCache.getLocales(recipients);
        } catch (Exception e) {
            log.warn("シフト割当通知の locale 一括解決に失敗（既定 locale で継続）: slotId={}, error={}",
                    slot.getId(), e.getMessage());
            locales = Map.of();
        }
        Object[] args = {slot.getSlotDate().toString(), slot.getStartTime().toString(), slot.getEndTime().toString()};
        int denied = 0;
        int failed = 0;
        for (Long recipientUserId : recipients) {
            try {
                // 組み立ても受信者単位で内側 try に入れる（1 人ぶんの組み立て失敗が他を巻き添えにしない）。
                Locale locale = Locale.forLanguageTag(locales.getOrDefault(recipientUserId, "ja"));
                NotificationDeliveryRequest request = new NotificationDeliveryRequest(
                        recipientUserId, type, NotificationPriority.NORMAL,
                        messageSource.getMessage(messageKeyPrefix + ".title", null, messageKeyPrefix + ".title", locale),
                        messageSource.getMessage(messageKeyPrefix + ".body", args, messageKeyPrefix + ".body", locale),
                        SOURCE_TYPE, scheduleId, NotificationScopeType.TEAM, teamId, MY_SHIFT_LINK, actorUserId);
                if (notificationDeliveryRunner.sendOne(request) == NotificationDeliveryResult.VISIBILITY_DENIED) {
                    denied++;
                    log.warn("シフト割当通知が visibility deny によりスキップされました: recipientUserId={}, type={}, "
                            + "scheduleId={}", recipientUserId, type, scheduleId);
                }
            } catch (Exception e) {
                failed++;
                log.error("シフト割当通知の配送に失敗しました: recipientUserId={}, type={}, scheduleId={}",
                        recipientUserId, type, scheduleId, e);
            }
        }
        if (failed > 0 || denied > 0) {
            log.warn("シフト割当通知の一括配送結果: type={}, scheduleId={}, slotId={}, total={}, failed={}, denied={}",
                    type, scheduleId, slot.getId(), recipients.size(), failed, denied);
        }
    }
}
