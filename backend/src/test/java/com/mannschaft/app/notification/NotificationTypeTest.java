package com.mannschaft.app.notification;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link NotificationType} カタログ enum の単体テスト（F04.3 §5）。
 */
@DisplayName("NotificationType 単体テスト")
class NotificationTypeTest {

    @Test
    @DisplayName("既存53種と欠席免除の新2種が定義されている")
    void 全55種別が定義() {
        // 内訳: 設計書§5 の通知種別（F03.4.5 §6.1 の RESERVATION_WAITLIST_OPENING を含む 25 種別）
        //       ＋ TODO_HANDED_OFF（後付け）＋ F20.3 ベータ特典の BETA_PERK_GRANTED/_REVOKED/_EXTENDED/
        //       _REVIEW_FLAGGED（4 種）＋ F03.4.5 §6.3 の RESERVATION_PENDING_EXPIRED（仮押さえ自動失効）
        //       ＋ F01.2 オーナー委譲承諾型の OWNERSHIP_TRANSFER_OFFERED / _DECLINED（2種）
        //       ＋ 柱①ADMINゼロ根治の ADMIN_SUCCESSION_FORCED（強制承継通知、1種）
        //       ＋ CMP-260901-1538 柱③-A「MEMBER 参加申請」の JOIN_REQUEST_RECEIVED /
        //         _APPROVED / _REJECTED（3種）
        //       ＋ 新規端末ログイン、募集ペナルティ解除・適用（3種）
        //       ＋ F01.2.1 §6.7 チーム加盟の TEAM_ORG_*（9種）
        //       ＋ L1-M の MODULE_EVENT_NOTICE（1種）
        //       ＋ CMP-261107-1833 招待付き新規登録の保留承認の INVITE_REISSUE_REQUESTED（招待権限者への再発行依頼、1種）
        //       ＋ CMP-261107-1833 PR3 依頼者への INVITE_REISSUED / INVITE_REISSUE_DECLINED（2種）
        //       ＋ C09 の欠席免除結果と運営反復通知（2種）
        //       ＋ CMP-261207-0834 ブログの掲載申請（申請・即掲載・承認・却下の 4種）
        //       ＋ CMP-261216-1048 PR-3 予約枠テンプレの担当者の警告 RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE（1種）
        //       ＋ CMP-261225-1649 送信 Webhook の宛先の自動停止 WEBHOOK_ENDPOINT_DISABLED（1種）
        //       ＋ CMP-261230-0855 インシデント INCIDENT_*（報告・割当・受付・解決・再オープン・クローズ・強制クローズ・SLA 超過の 8種）
        //       ＋ CMP-261124-2331 駐車区画の申請承認・却下・抽選結果（3種）
        //       = 計 72 種別。
        assertThat(NotificationType.values()).hasSize(72);
        assertThat(NotificationType.values())
                .contains(NotificationType.BETA_PERK_GRANTED, NotificationType.BETA_PERK_REVOKED,
                        NotificationType.BETA_PERK_EXTENDED, NotificationType.BETA_PERK_REVIEW_FLAGGED,
                        NotificationType.RESERVATION_PENDING_EXPIRED,
                        NotificationType.OWNERSHIP_TRANSFER_OFFERED,
                        NotificationType.OWNERSHIP_TRANSFER_DECLINED,
                        NotificationType.ADMIN_SUCCESSION_FORCED,
                        NotificationType.JOIN_REQUEST_RECEIVED,
                        NotificationType.BLOG_PUBLICATION_REQUESTED,
                        NotificationType.BLOG_PUBLICATION_AUTO_PUBLISHED,
                        NotificationType.BLOG_PUBLICATION_APPROVED,
                        NotificationType.BLOG_PUBLICATION_REJECTED,
                        NotificationType.JOIN_REQUEST_APPROVED,
                        NotificationType.JOIN_REQUEST_REJECTED,
                        NotificationType.NEW_DEVICE_LOGIN,
                        NotificationType.RECRUITMENT_PENALTY_LIFTED,
                        NotificationType.RECRUITMENT_PENALTY_APPLIED,
                        NotificationType.RECRUITMENT_WAIVER_RESULT,
                        NotificationType.RECRUITMENT_WAIVER_REPEAT_ALERT,
                        NotificationType.TEAM_ORG_APPLICATION_RECEIVED,
                        NotificationType.TEAM_ORG_APPLICATION_APPROVED,
                        NotificationType.TEAM_ORG_APPLICATION_REJECTED,
                        NotificationType.TEAM_ORG_INVITE_RECEIVED,
                        NotificationType.TEAM_ORG_INVITE_ACCEPTED,
                        NotificationType.TEAM_ORG_PENDING_EXPIRED,
                        NotificationType.TEAM_ORG_PENDING_CANCELLED_BY_SYSTEM,
                        NotificationType.TEAM_ORG_MEMBERSHIP_LEFT,
                        NotificationType.TEAM_ORG_MEMBERSHIP_REMOVED,
                        NotificationType.MODULE_EVENT_NOTICE,
                        NotificationType.WEBHOOK_ENDPOINT_DISABLED,
                        NotificationType.PARKING_APPLICATION_APPROVED,
                        NotificationType.PARKING_APPLICATION_REJECTED,
                        NotificationType.PARKING_LOTTERY_RESULT);
    }

    @Test
    @DisplayName("F03.4.5 §6.3: RESERVATION_PENDING_EXPIRED は NORMAL 優先度・sourceType=RESERVATION")
    void 仮押さえ失効通知の優先度とsourceType() {
        // 管理者の不作為による失効であり緊急性は無いため HIGH にしない（設計書 §6.3）。
        assertThat(NotificationType.RESERVATION_PENDING_EXPIRED.getPriority())
                .isEqualTo(NotificationPriority.NORMAL);
        // sourceType は F00 visibility / 受信権の判定キー。予約ドメインの既存種別と揃える。
        assertThat(NotificationType.RESERVATION_PENDING_EXPIRED.getSourceType()).isEqualTo("RESERVATION");
    }

    @Test
    @DisplayName("CMP-261216-1048 PR-3: RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE は NORMAL 優先度・sourceType=RESERVATION・既定で受信 ON")
    void テンプレ担当者警告の優先度とsourceType() {
        NotificationType type = NotificationType.valueOf("RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE");
        assertThat(type.getPriority()).isEqualTo(NotificationPriority.NORMAL);
        assertThat(type.getSourceType()).isEqualTo("RESERVATION");
        assertThat(type.isDefaultEnabled()).isTrue();
    }

    @ParameterizedTest(name = "{0} の既定の優先度は {1}")
    @CsvSource({
            "INCIDENT_REPORTED, NORMAL",
            "INCIDENT_ASSIGNED, NORMAL",
            "INCIDENT_ACKNOWLEDGED, NORMAL",
            "INCIDENT_RESOLVED, NORMAL",
            "INCIDENT_REOPENED, HIGH",
            "INCIDENT_CLOSED, LOW",
            "INCIDENT_FORCE_CLOSED, HIGH",
            // 送るときは URGENT。種別を URGENT にすると利用者が受信を切れなくなる（isLocked）ため HIGH に置く
            "INCIDENT_SLA_BREACHED, HIGH"
    })
    @DisplayName("CMP-261230-0855: インシデントの通知は sourceType=INCIDENT・既定で受信 ON で、利用者が受信を切れる")
    void インシデント通知の優先度とsourceType(String name, NotificationPriority priority) {
        NotificationType type = NotificationType.valueOf(name);
        assertThat(type.getPriority()).isEqualTo(priority);
        assertThat(type.getSourceType()).isEqualTo("INCIDENT");
        assertThat(type.isDefaultEnabled()).isTrue();
        assertThat(type.isLocked()).isFalse();
        assertThat(MandatoryNotificationTypes.isMandatory(name)).isFalse();
    }

    @Test
    @DisplayName("本人結果と運営反復通知は異なるソース種別と優先度を持つ")
    void 欠席免除通知の種別と優先度() {
        var result = NotificationType.RECRUITMENT_WAIVER_RESULT;
        assertThat(result.getSourceType()).isEqualTo("RECRUITMENT_WAIVER_RESULT");
        assertThat(result.getPriority()).isEqualTo(NotificationPriority.NORMAL);

        var repeat = NotificationType.RECRUITMENT_WAIVER_REPEAT_ALERT;
        assertThat(repeat.getSourceType()).isEqualTo("RECRUITMENT_WAIVER_REPEAT_ALERT");
        assertThat(repeat.getPriority()).isEqualTo(NotificationPriority.HIGH);
    }

    @Test
    @DisplayName("URGENT 種別（SAFETY_CHECK）は isLocked=true")
    void URGENTはロック() {
        assertThat(NotificationType.SAFETY_CHECK.getPriority()).isEqualTo(NotificationPriority.URGENT);
        assertThat(NotificationType.SAFETY_CHECK.isLocked()).isTrue();
    }

    @Test
    @DisplayName("非 URGENT 種別は isLocked=false")
    void 非URGENTは非ロック() {
        assertThat(NotificationType.SCHEDULE_CREATED.isLocked()).isFalse();
        assertThat(NotificationType.ATTENDANCE_RESPONDED.isLocked()).isFalse();
    }

    @Test
    @DisplayName("DAILY_DIGEST のみ既定 OFF（defaultEnabled=false）")
    void DAILY_DIGESTは既定OFF() {
        assertThat(NotificationType.DAILY_DIGEST.isDefaultEnabled()).isFalse();
        assertThat(NotificationType.SCHEDULE_CREATED.isDefaultEnabled()).isTrue();
        assertThat(NotificationType.BLOG_PUBLISHED.isDefaultEnabled()).isTrue();
    }

    @Test
    @DisplayName("labelKey は notification.type.{NAME}.label 形式")
    void ラベルキー形式() {
        assertThat(NotificationType.SCHEDULE_CREATED.getLabelKey())
                .isEqualTo("notification.type.SCHEDULE_CREATED.label");
    }

    @Test
    @DisplayName("fromValue: 既知の値は解決、未知の値・null は空")
    void fromValue() {
        assertThat(NotificationType.fromValue("BLOG_PUBLISHED"))
                .contains(NotificationType.BLOG_PUBLISHED);
        assertThat(NotificationType.fromValue("UNKNOWN_XYZ")).isEmpty();
        assertThat(NotificationType.fromValue(null)).isEmpty();
    }

    @Test
    @DisplayName("各種別が priority と sourceType を保持する")
    void priorityとsourceType保持() {
        assertThat(NotificationType.SCHEDULE_CANCELLED.getPriority()).isEqualTo(NotificationPriority.HIGH);
        assertThat(NotificationType.SCHEDULE_CANCELLED.getSourceType()).isEqualTo("SCHEDULE");
    }
}
