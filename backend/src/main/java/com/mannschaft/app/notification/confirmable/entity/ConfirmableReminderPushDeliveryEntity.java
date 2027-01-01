package com.mannschaft.app.notification.confirmable.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.entity.PushSubscriptionEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.Instant;
import java.util.UUID;

/** 自動リマインドの通知行・購読先ごとのプッシュ配信予約。状態遷移は予約リポジトリの条件付きSQLで行う。 */
@Entity
@Table(name = "confirmable_reminder_push_deliveries",
        uniqueConstraints = @UniqueConstraint(name = "uq_confirm_reminder_push_target",
                columnNames = {"notification_id", "subscription_id"}),
        indexes = {
                @Index(name = "idx_confirm_reminder_push_due", columnList = "status, next_attempt_at, id"),
                @Index(name = "idx_confirm_reminder_push_lease", columnList = "status, lease_until, id"),
                @Index(name = "idx_confirm_reminder_push_expiry", columnList = "status, expires_at, id"),
                @Index(name = "idx_confirm_reminder_push_finished", columnList = "finished_at, id"),
                @Index(name = "idx_confirm_reminder_push_subscription", columnList = "subscription_id")
        })
@Check(name = "chk_confirm_reminder_push_status", constraints = "status IN ('PENDING','CLAIMED','SENT','SKIPPED','FAILED')")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ConfirmableReminderPushDeliveryEntity extends UuidV7Entity {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "notification_id", foreignKey = @ForeignKey(name = "fk_confirm_reminder_push_notification"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    private NotificationEntity notification;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "subscription_id", foreignKey = @ForeignKey(name = "fk_confirm_reminder_push_subscription"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    private PushSubscriptionEntity subscription;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(nullable = false, columnDefinition = "INT UNSIGNED")
    @ColumnDefault("0")
    private int attemptCount;

    @Column(nullable = false, columnDefinition = "DATETIME(6)")
    private Instant nextAttemptAt;

    @Column(nullable = false, columnDefinition = "DATETIME(6)")
    private Instant expiresAt;

    @Column(columnDefinition = "DATETIME(6)")
    private Instant leaseUntil;

    @Column(columnDefinition = "BINARY(16)")
    private UUID claimToken;

    @Column(columnDefinition = "DATETIME(6)")
    private Instant sentAt;

    @Column(columnDefinition = "DATETIME(6)")
    private Instant finishedAt;

    @Column(length = 32)
    private String failureCode;
}
