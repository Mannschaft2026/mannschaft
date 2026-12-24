package com.mannschaft.app.reservation.event;

import com.mannschaft.app.admin.service.AdminBusinessAlertService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.service.NotificationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Locale;

/**
 * 予約枠テンプレの担当者が担当スタッフになれないことを、チームの管理者へ知らせる通知リスナー（CMP-261216-1048 PR-3）。
 *
 * <ul>
 *   <li>宛先は発行側（{@code ReservationGenerationStaffGuard}）が在籍で絞って解決済み。ここでは解決し直さない。</li>
 *   <li>宛先ごとに 1 件。本文の件数は確保できたテンプレの件数。{@code sourceType=RESERVATION}・{@code sourceId=null}
 *       （テンプレは通知の可視性の対象外で、宛先の選定がすべて）。</li>
 *   <li>宛先ごとに try/catch し、先の宛先の失敗で後の宛先を止めない。</li>
 *   <li>遷移先は {@code /teams/{slug}/reservations}。slug が解決できない・例外なら {@code /notifications}（通知は送る）。</li>
 *   <li>保証は最大 1 回。確保のコミット後にこの処理が落ちた場合の通知の消失は許容し、画面の警告（staffAssignable）で補う。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReservationTemplateStaffWarningNotificationListener {

    private static final String TITLE_KEY = "notification.reservation.admin.templateStaffUnassignable.title";
    private static final String BODY_KEY = "notification.reservation.admin.templateStaffUnassignable.body";

    private final NotificationService notificationService;
    private final MessageSource messageSource;
    private final UserLocaleCache userLocaleCache;
    /** 遷移先 URL の slug 解決用（Repository は直接使わず Service 経由）。 */
    private final TeamService teamService;
    private final AdminBusinessAlertService adminBusinessAlertService;

    /**
     * テンプレの担当者の警告を管理者へ送る。
     *
     * @param event 確保のコミット後に届くイベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。予約枠の自動生成で、テンプレの担当者が担当スタッフになれないことを管理者へ知らせる通知（同じテンプレについて直るまで 1 回）。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onUnassignable(ReservationTemplateStaffUnassignableEvent event) {
        if (event.recipientIds().isEmpty() || event.claimedTemplateIds().isEmpty()) {
            return;
        }
        String actionUrl = buildReservationsUrl(event.teamId());
        int count = event.claimedTemplateIds().size();
        for (Long recipientId : event.recipientIds()) {
            try {
                Locale locale = Locale.forLanguageTag(userLocaleCache.getLocale(recipientId));
                String title = messageSource.getMessage(TITLE_KEY, null,
                        "担当スタッフになれない担当者のテンプレがあります", locale);
                String body = messageSource.getMessage(BODY_KEY, new Object[]{count},
                        "担当スタッフになれない担当者が設定されたテンプレが " + count + " 件あります。", locale);
                notificationService.createNotification(
                        recipientId,
                        NotificationType.RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE.name(),
                        NotificationPriority.NORMAL,
                        title,
                        body,
                        "RESERVATION",
                        null,
                        NotificationScopeType.TEAM,
                        event.teamId(),
                        actionUrl,
                        null);
                adminBusinessAlertService.invalidateCache(recipientId);
            } catch (Exception e) {
                log.warn("予約枠テンプレの担当者の警告の通知に失敗しました: recipientId={}, teamId={}",
                        recipientId, event.teamId(), e);
            }
        }
    }

    /** チームの予約画面への遷移先（宛先ループの前に 1 回だけ）。slug が無い・例外なら通知一覧へ逃がす。 */
    private String buildReservationsUrl(Long teamId) {
        String slug;
        try {
            slug = teamService.getSlugById(teamId);
        } catch (Exception e) {
            log.warn("テンプレの担当者の警告の遷移先 slug を解決できません（/notifications で送ります）: teamId={}", teamId, e);
            slug = null;
        }
        return slug != null ? "/teams/" + slug + "/reservations" : "/notifications";
    }
}
