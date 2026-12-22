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
import java.util.UUID;

/** 確定済みの予算閾値通知を、警告ID単位の耐久ジョブへ引き渡す。 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetThresholdNoticeApi {
    public static final String RECIPIENT_SCOPE = "BUDGET_ALERT";
    public static final String NOTIFICATION_TYPE = "SHIFT_BUDGET_THRESHOLD_ALERT";

    private final NotificationOutboxIngestService outboxIngestService;

    public void enqueue(long alertId, long organizationId, long allocationId, int thresholdPercent) {
        if (alertId <= 0 || organizationId <= 0 || allocationId <= 0) {
            throw new IllegalArgumentException("予算閾値通知の識別子は正の値が必要です");
        }
        FanoutMessageKind kind = switch (thresholdPercent) {
            case 80 -> FanoutMessageKind.SHIFT_BUDGET_THRESHOLD_80;
            case 100 -> FanoutMessageKind.SHIFT_BUDGET_THRESHOLD_100;
            case 120 -> FanoutMessageKind.SHIFT_BUDGET_THRESHOLD_120;
            default -> throw new IllegalArgumentException("予算閾値が不正です");
        };

        UUID identity = UUID.nameUUIDFromBytes((NOTIFICATION_TYPE + ":" + alertId).getBytes(StandardCharsets.UTF_8));
        var command = new FanoutEnqueueCommand(
                RECIPIENT_SCOPE, Long.toString(alertId), NOTIFICATION_TYPE, identity, organizationId,
                NotificationPriority.NORMAL, null, "SHIFT_BUDGET_ALLOCATION", allocationId,
                "/admin/shift-budget/allocations?allocationId=" + allocationId, false, kind,
                List.of(Integer.toString(thresholdPercent)), FanoutEnqueueCommand.ShardMode.FIXED_SINGLE);
        outboxIngestService.ingest(NotificationOutboxPayload.fanout(command));
    }
}
