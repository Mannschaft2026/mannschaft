package com.mannschaft.app.notification.confirmable.dto;

import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

/**
 * F04.9 受信者本人が 1 件の確認通知を読むための応答（{@code GET /api/v1/me/confirmable-notifications/{id}}）。
 *
 * <p>CMP-261002-1602。CANCELLED / EXPIRED も 200 で返し、状態は {@link #status} に載せる。</p>
 */
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder(toBuilder = true)
public class MyConfirmableNotificationResponse {

    private Long id;
    private String title;
    private String body;
    private ConfirmableNotificationPriority priority;
    private ConfirmableNotificationStatus status;
    private ScopeType scopeType;
    private Long scopeId;
    /** スコープ表示名（解決できなければ NULL）。 */
    private String scopeName;
    private OffsetDateTime deadlineAt;
    /** 関連ページ（無ければ NULL）。 */
    private String actionUrl;
    /** 本人が確認済みか。 */
    private Boolean isConfirmed;
    private OffsetDateTime confirmedAt;
    private OffsetDateTime createdAt;
}
