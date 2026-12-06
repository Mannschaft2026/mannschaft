package com.mannschaft.app.recruitment.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReference;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReferenceQuery;
import com.mannschaft.app.recruitment.visibility.RecruitmentNoShowWaiverNotificationLinks;
import com.mannschaft.app.role.service.RoleService;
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

/** 欠席免除の確定後、本人への結果と運営への反復通知を受信者ごとの独立TXで配送する。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverNotificationListener {

    private final RecruitmentNoShowWaiverReferenceQuery referenceQuery;
    private final NotificationDeliveryRunner deliveryRunner;
    private final RoleService roleService;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "確定済みの募集免除の結果と運営への反復通知は募集機能の稼働状態にかかわらず配送する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onCommitted(RecruitmentNoShowWaiverCommittedEvent event) {
        sendTarget(event);
        if (event.repeatAlertRequested()) {
            sendRepeatAlert(event);
        }
    }

    private void sendTarget(RecruitmentNoShowWaiverCommittedEvent event) {
        try {
            Long sourceId = event.sourceNoShowRecordId();
            RecruitmentNoShowWaiverReference reference = referenceQuery.findTargetResultReferences(
                    event.targetUserId(), List.of(sourceId)).get(sourceId);
            if (!matches(reference, event)) {
                log.warn("募集免除の本人通知が確定原本に一致しません: operationId={}", event.operationId());
                return;
            }
            Locale locale = localeFor(event.targetUserId());
            String bodyKey = switch (event.outcome()) {
                case LIFTED -> "notification.recruitment.waiver.result.lifted";
                case CONTINUES -> "notification.recruitment.waiver.result.continues";
                case LIFTED_WITH_REMAINING_RESTRICTION -> "notification.recruitment.waiver.result.remaining";
            };
            NotificationType type = NotificationType.RECRUITMENT_WAIVER_RESULT;
            deliveryRunner.sendOne(new NotificationDeliveryRequest(
                    event.targetUserId(), type.name(), type.getPriority(),
                    messageSource.getMessage(type.getLabelKey(), null, locale),
                    messageSource.getMessage(bodyKey, new Object[]{event.actorDisplayName()}, locale),
                    type.getSourceType(), sourceId, NotificationScopeType.valueOf(reference.scopeType().name()),
                    reference.scopeId(), RecruitmentNoShowWaiverNotificationLinks.target(reference.operationId()), null));
        } catch (RuntimeException e) {
            log.error("募集免除の本人通知を配送できません: operationId={}", event.operationId(), e);
        }
    }

    private void sendRepeatAlert(RecruitmentNoShowWaiverCommittedEvent event) {
        Long sourceId = event.sourceNoShowRecordId();
        List<Long> recipients;
        try {
            RecruitmentNoShowWaiverReference reference =
                    referenceQuery.findRequestedRepeatAlertReferences(List.of(sourceId)).get(sourceId);
            if (!matches(reference, event)) {
                log.warn("募集免除の反復通知が確定原本に一致しません: operationId={}", event.operationId());
                return;
            }
            recipients = roleService.getSystemAdminUserIds().stream().distinct().toList();
        } catch (RuntimeException e) {
            log.error("募集免除の反復通知の宛先を取得できません: operationId={}", event.operationId(), e);
            return;
        }
        if (recipients.isEmpty()) {
            return;
        }
        Map<Long, String> locales = localesFor(recipients);
        NotificationType type = NotificationType.RECRUITMENT_WAIVER_REPEAT_ALERT;
        for (Long userId : recipients) {
            try {
                Locale locale = Locale.forLanguageTag(locales.getOrDefault(userId, "ja"));
                deliveryRunner.sendOne(new NotificationDeliveryRequest(
                        userId, type.name(), type.getPriority(),
                        messageSource.getMessage(type.getLabelKey(), null, locale),
                        messageSource.getMessage("notification.recruitment.waiver.repeat", null, locale),
                        type.getSourceType(), sourceId, NotificationScopeType.SYSTEM, null,
                        RecruitmentNoShowWaiverNotificationLinks.system(event.operationId()), null));
            } catch (RuntimeException e) {
                log.error("募集免除の反復通知を配送できません: operationId={}, recipientUserId={}",
                        event.operationId(), userId, e);
            }
        }
    }

    private Locale localeFor(Long userId) {
        try {
            return Locale.forLanguageTag(userLocaleCache.getLocale(userId));
        } catch (RuntimeException e) {
            log.warn("募集免除通知の受信者ロケールを取得できません: recipientUserId={}", userId, e);
            return Locale.JAPANESE;
        }
    }

    private Map<Long, String> localesFor(List<Long> userIds) {
        try {
            return userLocaleCache.getLocales(userIds);
        } catch (RuntimeException e) {
            log.warn("募集免除の反復通知のロケールを一括取得できません", e);
            return Map.of();
        }
    }

    private static boolean matches(RecruitmentNoShowWaiverReference reference,
                                   RecruitmentNoShowWaiverCommittedEvent event) {
        return reference != null && reference.operationId().equals(event.operationId())
                && reference.scopeType() == event.scopeType() && reference.scopeId().equals(event.scopeId());
    }
}
