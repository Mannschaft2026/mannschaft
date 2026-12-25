package com.mannschaft.app.cms.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.role.service.RoleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;

/**
 * ブログの掲載申請の通知配送リスナー（CMP-261207-0834。仕様 F06.1「掲載申請フロー」の通知）。
 *
 * <p>申請・即掲載・承認・却下の業務トランザクションが commit された後（{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で
 * 発火する。業務 TX 内では通知を作らずイベントの発行だけに留める（通知のトランザクション境界の番人。金型:
 * {@code JoinRequestNotificationListener}）。申請が 4xx・ロールバックになったときはイベントが配送されず、通知も作られない。</p>
 *
 * <ul>
 *   <li>申請（承認不要 OFF）・即掲載（承認不要 ON）: 掲載先のスコープ管理者（ADMIN ＋ {@code MANAGE_CONTENT} を持つ
 *       DEPUTY_ADMIN。審査できる人と同じ判定）へ。宛先の解決は掲載先ごとに 1 回（宛先の人数に比例したロールの照会をしない）。</li>
 *   <li>承認・却下: 申請者へ（却下は理由つき）。承認で写しがまだ公開されていない（予約掲載・予約中の写しの差し替え）
 *       ときは「掲載されました」と断定せず、掲載の予定日時を伝える。</li>
 *   <li>操作した本人は宛先から除く（管理者の自己申請・自己承認。裁定 Q1=(a)）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BlogPublicationNotificationListener {

    static final String NOTIF_REQUESTED = "BLOG_PUBLICATION_REQUESTED";
    static final String NOTIF_AUTO_PUBLISHED = "BLOG_PUBLICATION_AUTO_PUBLISHED";
    static final String NOTIF_APPROVED = "BLOG_PUBLICATION_APPROVED";
    static final String NOTIF_REJECTED = "BLOG_PUBLICATION_REJECTED";

    /** 宛先の副管理者に要求する権限（審査の門と同じ）。 */
    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";
    private static final String SOURCE_TYPE = "BLOG_POST";
    /** 予約掲載の日時の表記（業務ローカル時刻。写しの published_at と同じ時間基準）。 */
    private static final DateTimeFormatter SCHEDULED_AT_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm");

    private final NotificationHelper notificationHelper;
    private final RoleService roleService;

    /** 業務ローカル時刻の壁時計（{@code ClockConfig#wallClock}）。予約日時を写しの published_at と同じ時間基準で表記する。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /** 申請を掲載先のスコープ管理者へ通知する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "CMP-261207-0834 掲載申請の受付通知。止めても申請（DB行）は作成済みで業務影響は無いが、"
                    + "管理者が審査待ちに気づけなくなる。イベントは再生されないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRequested(BlogPublicationRequestedEvent event) {
        try {
            notifyManagers(event.teamId(), event.organizationId(), event.applicantId(), NOTIF_REQUESTED,
                    "掲載申請が届きました",
                    "個人ブログの記事「" + safe(event.title()) + "」の掲載申請が届きました。審査してください。");
        } catch (Exception e) {
            log.error("掲載申請の受付通知の配送に失敗しました: requestId={}", event.requestId(), e);
        }
    }

    /** 承認不要設定による即時掲載を掲載先のスコープ管理者へ通知する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "CMP-261207-0834 即時掲載の通知。止めても掲載（写し）は確定済みで業務影響は無いが、"
                    + "管理者が審査なしの掲載に気づけなくなる。イベントは再生されないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAutoPublished(BlogPublicationAutoPublishedEvent event) {
        try {
            notifyManagers(event.teamId(), event.organizationId(), event.applicantId(), NOTIF_AUTO_PUBLISHED,
                    "記事が掲載されました",
                    "承認不要の設定により、個人ブログの記事「" + safe(event.title()) + "」が掲載されました。");
        } catch (Exception e) {
            log.error("即時掲載の通知の配送に失敗しました: requestId={}, copyPostId={}",
                    event.requestId(), event.copyPostId(), e);
        }
    }

    /** 承認を申請者へ通知する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "CMP-261207-0834 掲載申請の承認通知。止めても掲載（写し）は確定済みで業務影響は無いが、"
                    + "申請者が結果に気づけなくなる。イベントは再生されないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onApproved(BlogPublicationApprovedEvent event) {
        try {
            String body = event.scheduledAt() == null
                    ? "個人ブログの記事「" + safe(event.title()) + "」の掲載申請が承認され、掲載されました。"
                    : "個人ブログの記事「" + safe(event.title()) + "」の掲載申請が承認されました。"
                            + LocalDateTime.ofInstant(event.scheduledAt(), wallClock.getZone()).format(SCHEDULED_AT_FORMAT)
                            + " に掲載される予定です。";
            notifyApplicant(event.applicantId(), event.reviewerId(), event.teamId(), event.organizationId(),
                    NOTIF_APPROVED, "掲載申請が承認されました", body);
        } catch (Exception e) {
            log.error("掲載申請の承認通知の配送に失敗しました: requestId={}", event.requestId(), e);
        }
    }

    /** 却下を申請者へ理由つきで通知する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "CMP-261207-0834 掲載申請の却下通知。止めても却下は確定済みで業務影響は無いが、"
                    + "申請者が結果と理由に気づけなくなる。イベントは再生されないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRejected(BlogPublicationRejectedEvent event) {
        try {
            notifyApplicant(event.applicantId(), event.reviewerId(), event.teamId(), event.organizationId(),
                    NOTIF_REJECTED, "掲載申請が却下されました",
                    "個人ブログの記事「" + safe(event.title()) + "」の掲載申請が却下されました。理由: "
                            + safe(event.rejectionReason()));
        } catch (Exception e) {
            log.error("掲載申請の却下通知の配送に失敗しました: requestId={}", event.requestId(), e);
        }
    }

    private void notifyManagers(Long teamId, Long organizationId, Long actorId, String type, String title,
                                String body) {
        boolean team = teamId != null;
        Long scopeId = team ? teamId : organizationId;
        List<Long> managers = team
                ? roleService.getAdminAndDelegatedDeputyUserIdsByTeamId(scopeId, MANAGE_CONTENT)
                : roleService.getAdminAndDelegatedDeputyUserIdsByOrganizationId(scopeId, MANAGE_CONTENT);
        NotificationScopeType scopeType = team ? NotificationScopeType.TEAM : NotificationScopeType.ORGANIZATION;
        for (Long userId : managers) {
            if (Objects.equals(userId, actorId)) {
                continue;
            }
            notificationHelper.notify(userId, type, title, body, SOURCE_TYPE, null, scopeType, scopeId, null,
                    actorId);
        }
    }

    private void notifyApplicant(Long applicantId, Long actorId, Long teamId, Long organizationId, String type,
                                 String title, String body) {
        if (applicantId == null || applicantId.equals(actorId)) {
            return;
        }
        boolean team = teamId != null;
        notificationHelper.notify(applicantId, type, title, body, SOURCE_TYPE, null,
                team ? NotificationScopeType.TEAM : NotificationScopeType.ORGANIZATION,
                team ? teamId : organizationId, null, actorId);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
