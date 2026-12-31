package com.mannschaft.app.notification.service;

import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 個人データの出力（GDPR）に渡す通知の窓口（通知ドメイン。CMP-261231-2120）。 */
@Service
@RequiredArgsConstructor
public class NotificationPersonalDataService {

    private final NotificationRepository notificationRepository;

    /**
     * 本人宛ての通知を全件返す。画面の一覧と違い、スヌーズ中の通知も含める。
     *
     * @param userId 本人
     * @return 通知の新しい順。項目名と値の形は、行をそのまま直列化していた従来の出力と同じ
     */
    public List<Map<String, Object>> collectForExport(Long userId) {
        return notificationRepository.findAllByUserIdForExport(userId).stream()
                .map(NotificationPersonalDataService::toExportRow)
                .toList();
    }

    private static Map<String, Object> toExportRow(NotificationEntity n) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", n.getId());
        row.put("userId", n.getUserId());
        row.put("organizationId", n.getOrganizationId());
        row.put("notificationType", n.getNotificationType());
        row.put("priority", n.getPriority());
        row.put("title", n.getTitle());
        row.put("body", n.getBody());
        row.put("sourceType", n.getSourceType());
        row.put("sourceId", n.getSourceId());
        row.put("scopeType", n.getScopeType());
        row.put("scopeId", n.getScopeId());
        row.put("actionUrl", n.getActionUrl());
        row.put("actorId", n.getActorId());
        row.put("isRead", n.getIsRead());
        row.put("readAt", n.getReadAt());
        row.put("channelsSent", n.getChannelsSent());
        row.put("snoozedUntil", n.getSnoozedUntil());
        row.put("createdAt", n.getCreatedAt());
        row.put("alreadyRead", n.isAlreadyRead());
        return row;
    }
}
