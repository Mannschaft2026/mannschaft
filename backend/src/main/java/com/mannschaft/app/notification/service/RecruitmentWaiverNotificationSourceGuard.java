package com.mannschaft.app.notification.service;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.NotificationSourceTypeMapper;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.notification.NotificationScopeType;

import java.util.Objects;

/** 募集免除通知の作成・配信の両方で型、ソース、宛先および導線を照合する。 */
final class RecruitmentWaiverNotificationSourceGuard {

    private RecruitmentWaiverNotificationSourceGuard() {
    }

    static boolean applies(String notificationType, String sourceType) {
        return isWaiverType(notificationType) || isWaiverType(sourceType);
    }

    static boolean canView(ContentVisibilityChecker checker, String notificationType, String sourceType,
                           Long sourceId, Long userId, NotificationScopeType scopeType, Long scopeId, String actionUrl) {
        if (!Objects.equals(notificationType, sourceType) || sourceId == null || sourceId <= 0
                || userId == null || userId <= 0 || scopeType == null || actionUrl == null) {
            return false;
        }
        return NotificationSourceTypeMapper.resolve(sourceType)
                .filter(ReferenceType::isRecruitmentWaiverNotification)
                .filter(type -> type.name().equals(sourceType))
                .map(type -> checker.canViewWaiverNotificationSourceIsolated(
                        type, sourceId, userId, scopeType.name(), scopeId, actionUrl))
                .orElse(false);
    }

    private static boolean isWaiverType(String type) {
        return NotificationSourceTypeMapper.resolve(type).filter(ReferenceType::isRecruitmentWaiverNotification).isPresent();
    }
}
