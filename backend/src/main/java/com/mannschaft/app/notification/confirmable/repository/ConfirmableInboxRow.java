package com.mannschaft.app.notification.confirmable.repository;

import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.membership.ScopeType;

import java.time.LocalDateTime;

/** 受信箱の判定用の行（題名・本文は読まない。CMP-270101-0901）。 */
public interface ConfirmableInboxRow {
    Long getId();

    Long getNotificationId();

    ConfirmableNotificationPriority getPriority();

    LocalDateTime getDeadlineAt();

    ScopeType getScopeType();

    Long getScopeId();

    LocalDateTime getCreatedAt();
}
