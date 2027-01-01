package com.mannschaft.app.notification;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link NotificationType} の範囲内／範囲外の印の全数照合（陣 A4-7 T2・S4・AC-6。先行リリース 戦役 CMP-261201-2347）。
 *
 * <p>全種別がどちらか一方の表に載ることを要求する。種別を足すと本試験が赤になり、範囲外かどうかの判断を迫る。</p>
 */
@DisplayName("NotificationType の範囲内／範囲外の分類（A4-7 T2）")
class NotificationTypeExtendedScopeTest {

    /** 範囲外: 予約 9（CMP-261216-1048 PR-3 のテンプレの担当者の警告を含む）・ベータ特典 4・募集 4・送信 Webhook 1・インシデント 8・駐車場申請 3。 */
    private static final Set<String> OUT_OF_SCOPE = Set.of(
            "RESERVATION_REMINDER", "RESERVATION_CONFIRMED", "RESERVATION_CANCELLED", "RESERVATION_RECEIVED",
            "RESERVATION_PENDING_APPROVAL", "RESERVATION_CANCELLED_BY_MEMBER", "RESERVATION_WAITLIST_OPENING",
            "RESERVATION_PENDING_EXPIRED", "RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE",
            "BETA_PERK_GRANTED", "BETA_PERK_REVOKED", "BETA_PERK_EXTENDED", "BETA_PERK_REVIEW_FLAGGED",
            "RECRUITMENT_PENALTY_LIFTED", "RECRUITMENT_WAIVER_RESULT", "RECRUITMENT_WAIVER_REPEAT_ALERT",
            "RECRUITMENT_PENALTY_APPLIED", "WEBHOOK_ENDPOINT_DISABLED",
            "INCIDENT_REPORTED", "INCIDENT_ASSIGNED", "INCIDENT_ACKNOWLEDGED", "INCIDENT_RESOLVED",
            "INCIDENT_REOPENED", "INCIDENT_CLOSED", "INCIDENT_FORCE_CLOSED", "INCIDENT_SLA_BREACHED",
            "PARKING_APPLICATION_APPROVED", "PARKING_APPLICATION_REJECTED", "PARKING_LOTTERY_RESULT");

    /** 範囲内。 */
    private static final Set<String> IN_SCOPE = Set.of(
            "SCHEDULE_CREATED", "SCHEDULE_UPDATED", "SCHEDULE_CANCELLED", "ATTENDANCE_REMINDER",
            "ATTENDANCE_RESPONDED", "CHAT_MENTION", "CHAT_DM", "TIMELINE_MENTION", "TIMELINE_REPLY",
            "BLOG_PUBLISHED", "BLOG_PUBLICATION_REQUESTED", "BLOG_PUBLICATION_AUTO_PUBLISHED",
            "BLOG_PUBLICATION_APPROVED", "BLOG_PUBLICATION_REJECTED", "ANNOUNCEMENT", "SURVEY_CREATED",
            "SAFETY_CHECK", "MEMBER_JOINED", "MODULE_AVAILABLE", "SYSTEM_NOTICE", "MODULE_EVENT_NOTICE",
            "INQUIRY_RECEIVED", "DAILY_DIGEST", "TODO_HANDED_OFF", "OWNERSHIP_TRANSFER_OFFERED",
            "OWNERSHIP_TRANSFER_DECLINED", "ADMIN_SUCCESSION_FORCED", "JOIN_REQUEST_RECEIVED",
            "JOIN_REQUEST_APPROVED", "JOIN_REQUEST_REJECTED", "INVITE_REISSUE_REQUESTED", "INVITE_REISSUED",
            "INVITE_REISSUE_DECLINED", "NEW_DEVICE_LOGIN", "TEAM_ORG_APPLICATION_RECEIVED",
            "TEAM_ORG_APPLICATION_APPROVED", "TEAM_ORG_APPLICATION_REJECTED", "TEAM_ORG_INVITE_RECEIVED",
            "TEAM_ORG_INVITE_ACCEPTED", "TEAM_ORG_PENDING_EXPIRED", "TEAM_ORG_PENDING_CANCELLED_BY_SYSTEM",
            "TEAM_ORG_MEMBERSHIP_LEFT", "TEAM_ORG_MEMBERSHIP_REMOVED");

    @Test
    @DisplayName("enum の全値が範囲内・範囲外のどちらか一方に分類されている")
    void 全値を照合する() {
        Set<String> all = Arrays.stream(NotificationType.values()).map(Enum::name).collect(Collectors.toSet());
        assertThat(IN_SCOPE).doesNotContainAnyElementsOf(OUT_OF_SCOPE);
        assertThat(all).containsExactlyInAnyOrderElementsOf(
                java.util.stream.Stream.concat(IN_SCOPE.stream(), OUT_OF_SCOPE.stream()).toList());
    }

    @Test
    @DisplayName("isExtendedScope は範囲外の 29 種別だけ true")
    void 範囲外の印() {
        Set<String> marked = Arrays.stream(NotificationType.values())
                .filter(NotificationType::isExtendedScope)
                .map(Enum::name)
                .collect(Collectors.toSet());
        assertThat(marked).containsExactlyInAnyOrderElementsOf(OUT_OF_SCOPE);
    }
}
