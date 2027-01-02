package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;

/**
 * 統合インボックス（F04.11）の CONFIRMABLE ソース用の読み取り窓口（CMP-270101-0901）。
 * 受信箱が確認通知の Entity・Repository を直接読まないよう、値だけを返す。
 */
@Service
@RequiredArgsConstructor
public class ConfirmableInboxQueryService {

    private final ConfirmableNotificationRecipientRepository recipientRepository;

    /**
     * 判定用の行（題名・本文は持たない）。{@code deadlineAt}・{@code createdAt} は行の壁時計を UTC オフセットで瞬間にしたもの。
     *
     * @param recipientId    受信者行の ID
     * @param notificationId 確認通知（親）の ID
     */
    public record ConfirmableRow(Long recipientId, Long notificationId, String priority, Instant deadlineAt,
                                 String scopeType, Long scopeId, Instant createdAt) {
    }

    /** 表示する中身（{@code actionUrl} は空なら受信者本人の確認画面で補った値）。 */
    public record ConfirmableContent(Long recipientId, String title, String body, String actionUrl) {
    }

    /** 本人がまだ確認していない、確認できる（親が ACTIVE の）確認通知の判定用の行を、新しい順に最大 {@code limit} 件返す。 */
    public List<ConfirmableRow> findRows(Long userId, int limit) {
        return recipientRepository.findInboxRows(userId, Limit.of(limit)).stream()
                .map(r -> new ConfirmableRow(r.getId(), r.getNotificationId(),
                        r.getPriority() != null ? r.getPriority().name() : null,
                        toInstant(r.getDeadlineAt()),
                        r.getScopeType() != null ? r.getScopeType().name() : null,
                        r.getScopeId(),
                        toInstant(r.getCreatedAt())))
                .toList();
    }

    /** 指定した受信者行のうち、いまも {@link #findRows} の条件に合うものの中身。 */
    public List<ConfirmableContent> findContents(Long userId, Collection<Long> recipientIds) {
        return recipientRepository.findInboxContents(userId, recipientIds).stream()
                .map(r -> new ConfirmableContent(r.getId(), r.getTitle(), r.getBody(),
                        r.getActionUrl() != null && !r.getActionUrl().isBlank()
                                ? r.getActionUrl()
                                : ConfirmableNotificationLinks.receiverPath(r.getNotificationId())))
                .toList();
    }

    /** 本人宛てで、受信者から外されていないか。 */
    public boolean isVisibleTo(Long userId, Long recipientId) {
        return recipientRepository.findById(recipientId)
                .filter(r -> r.getExcludedAt() == null)
                .filter(r -> userId.equals(r.getRecipientUserId()))
                .isPresent();
    }

    private static Instant toInstant(LocalDateTime value) {
        return value != null ? value.toInstant(ZoneOffset.UTC) : null;
    }
}
