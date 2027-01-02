package com.mannschaft.app.notification.repository;

import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.dto.NotificationInboxRowView;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import lombok.RequiredArgsConstructor;
import org.hibernate.query.NativeQuery;
import org.hibernate.type.StandardBasicTypes;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 統合インボックス（F04.11）の 1 段目: 本人に見える通知を、題名・本文を読まずに判定用の列だけで読む（CMP-270101-0901）。
 *
 * <p>親チーム上限（{@link NotificationRepository#TEAM_CONTENT_CAP}）を掛けるためネイティブ SQL にする。{@code created_at} は
 * 型を明示して読む（明示しないと {@code hibernate.jdbc.time_zone} が効かず、Entity で読んだ値とずれうるため）。</p>
 */
@Repository
@RequiredArgsConstructor
public class NotificationInboxRowRepository {

    /**
     * 並びは上限で切るときに残す順: InboxPriority 相当の優先度（{@code InboxPriorityNormalizer.mapNotification} と同じ写像）→
     * 新しい順 → ID 降順。
     */
    private static final String ROWS_SQL = "SELECT n.id, n.priority, n.is_read, n.scope_type, n.scope_id, n.source_type,"
            + " n.source_id, n.notification_type, n.action_url, n.created_at FROM notifications n"
            + " WHERE n.user_id = :userId AND n.notification_type <> :excludedType"
            + NotificationRepository.TEAM_CONTENT_CAP
            + " ORDER BY CASE n.priority WHEN 'URGENT' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'LOW' THEN 3 ELSE 2 END,"
            + " n.created_at DESC, n.id DESC";

    private final EntityManager em;

    /**
     * 本人に見える通知の判定用の行（最大 {@code limit} 件。{@code excludedType} の通知種別を除く）。
     *
     * @param userId       本人
     * @param excludedType 除外する通知種別（スヌーズ復帰 push）
     * @param limit        最大件数（1 以上）
     */
    public List<NotificationInboxRowView> findRows(Long userId, String excludedType, int limit) {
        @SuppressWarnings("unchecked")
        NativeQuery<Tuple> query = em.createNativeQuery(ROWS_SQL, Tuple.class).unwrap(NativeQuery.class);
        return query.addScalar("id", StandardBasicTypes.LONG)
                .addScalar("priority", StandardBasicTypes.STRING)
                .addScalar("is_read", StandardBasicTypes.BOOLEAN)
                .addScalar("scope_type", StandardBasicTypes.STRING)
                .addScalar("scope_id", StandardBasicTypes.LONG)
                .addScalar("source_type", StandardBasicTypes.STRING)
                .addScalar("source_id", StandardBasicTypes.LONG)
                .addScalar("notification_type", StandardBasicTypes.STRING)
                .addScalar("action_url", StandardBasicTypes.STRING)
                .addScalar("created_at", StandardBasicTypes.LOCAL_DATE_TIME)
                .setParameter("userId", userId)
                .setParameter("excludedType", excludedType)
                .setMaxResults(limit)
                .getResultList().stream().map(NotificationInboxRowRepository::toRow).toList();
    }

    private static NotificationInboxRowView toRow(Tuple t) {
        String sourceType = t.get("source_type", String.class);
        Long sourceId = t.get("source_id", Long.class);
        String actionUrl = ConfirmableNotificationLinks.inboxActionUrl(t.get("action_url", String.class),
                sourceType, sourceId, t.get("notification_type", String.class));
        LocalDateTime createdAt = t.get("created_at", LocalDateTime.class);
        return new NotificationInboxRowView(
                t.get("id", Long.class),
                t.get("priority", String.class),
                Boolean.TRUE.equals(t.get("is_read", Boolean.class)),
                t.get("scope_type", String.class),
                t.get("scope_id", Long.class),
                sourceType,
                sourceId,
                actionUrl != null && !actionUrl.isBlank(),
                createdAt != null ? createdAt.toInstant(ZoneOffset.UTC) : null);
    }
}
