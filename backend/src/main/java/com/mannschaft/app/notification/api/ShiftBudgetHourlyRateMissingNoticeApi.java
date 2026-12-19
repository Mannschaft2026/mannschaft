package com.mannschaft.app.notification.api;

import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.fanout.FanoutEnqueueCommand;
import com.mannschaft.app.notification.fanout.FanoutMessageKind;
import com.mannschaft.app.notification.outbox.NotificationOutboxIngestService;
import com.mannschaft.app.notification.outbox.NotificationOutboxPayload;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 時給未設定の通知を、公開処理から通知の outbox へ引き渡す。 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetHourlyRateMissingNoticeApi {

    public static final String RECIPIENT_SCOPE = "ORG_BUDGET_ADMINS";

    private static final String NOTIFICATION_TYPE = "SHIFT_BUDGET_HOURLY_RATE_MISSING";

    private final NotificationOutboxIngestService outboxIngestService;

    /** 1 回の公開処理につき、組織ごとに 1 件の配信を受け付ける。 */
    public void enqueue(UUID executionId, long organizationId, long scheduleId, String teamSlug) {
        Objects.requireNonNull(executionId, "executionId");
        if (organizationId <= 0 || scheduleId <= 0) {
            throw new IllegalArgumentException("organizationId と scheduleId は正の値が必要です");
        }

        String identity = NOTIFICATION_TYPE + ":" + executionId + ":" + organizationId;
        UUID idempotencyKey = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
        String actionUrl = teamSlug == null ? null : "/teams/" + teamSlug + "/settings/hourly-rate";
        FanoutEnqueueCommand command = new FanoutEnqueueCommand(
                RECIPIENT_SCOPE, Long.toString(organizationId), NOTIFICATION_TYPE, idempotencyKey,
                organizationId, NotificationPriority.HIGH, null, NOTIFICATION_TYPE, scheduleId, actionUrl, false,
                FanoutMessageKind.SHIFT_BUDGET_HOURLY_RATE_MISSING, List.of(),
                FanoutEnqueueCommand.ShardMode.FIXED_SINGLE);
        outboxIngestService.ingest(NotificationOutboxPayload.fanout(command));
    }
}
