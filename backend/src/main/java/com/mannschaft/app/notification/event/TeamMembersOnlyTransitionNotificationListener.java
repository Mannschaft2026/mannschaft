package com.mannschaft.app.notification.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationBulkFanoutService;
import com.mannschaft.app.team.event.TeamMembersOnlyTransitionedEvent;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * チームの非公開化で外したサポーター・ゲストへ 1 人 1 通の通知を作るリスナー
 * （CMP-261124-0159・F01.2 03「非公開化フロー」手順 6・F01.2 02「通知文」）。
 *
 * <p>{@link TeamMembersOnlyTransitionedEvent} を発行元のコミット後（{@code AFTER_COMMIT}）に非同期（{@code notification-fanout-pool}。
 * 満杯でも CallerRuns で取りこぼさない）で受ける。
 * ロールバックしたトランザクションからは届かないので、後始末が取り消されたときは 1 通も作らない（AC-0159-55）。</p>
 *
 * <ul>
 *   <li><b>宛先</b>: 外した本人だけ（サポーターとゲストの user_id。重複は除く）。チームのメンバー・管理者には送らない。</li>
 *   <li><b>スコープ</b>: 受信者本人（{@code PERSONAL}）で保存する。チームの scope で保存すると、F00 §20.3.1 の読み出し時の
 *       除外（非公開チームで MEMBER 未満には出さない）により外された本人に見えなくなるため。sourceType は
 *       可視性の Resolver に対応しない値（{@link #SOURCE_TYPE}）にする。</li>
 *   <li><b>件数</b>: 1,000 人単位でバルク INSERT＋チャンクコミット（{@link NotificationBulkFanoutService}）。
 *       受信者ごとのロケールは 1 区切りに 1 回の一括取得で解決する。</li>
 *   <li><b>失敗</b>: 区切り単位で ERROR ログとメトリクス（{@value #FAILURE_METRIC}）に残し、他の区切りは続ける。
 *       公開範囲の変更と後始末は既にコミット済みで、外された利用者の閲覧は F00 §20 の上限で拒否されたまま（AC-0159-103）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TeamMembersOnlyTransitionNotificationListener {

    static final String NOTIFICATION_TYPE = "TEAM_MEMBERS_ONLY_REMOVED";
    /** 可視性の Resolver に対応しない sourceType（NotificationSourceTypeMapper に載せない＝送り元チームの可視性で絞らない）。 */
    static final String SOURCE_TYPE = "TEAM_VISIBILITY_TRANSITION";
    static final String FAILURE_METRIC = "mannschaft.team.members_only_transition.notification.failures";
    /** 1 区切り（1 トランザクション・1 バルク INSERT）の受信者数。 */
    static final int CHUNK_SIZE = 1000;

    private final NotificationBulkFanoutService notificationBulkFanoutService;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;
    private final MeterRegistry meterRegistry;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "チームの公開範囲をメンバー限定にして外したサポーター・ゲストへ外したことを知らせる通知であり、"
                    + "止めると本人が理由を知る手段が無くなるため常時実行する（後始末そのものは発行元トランザクションで確定済み）")
    // event-pool（AbortPolicy）に載せると、満杯のときコミット後の通知タスクが丸ごと失われる（呼び出し元の AFTER_COMMIT で
    // 例外になるだけで誰も再試行しない）。通知の一括配信用の notification-fanout-pool（満杯時は CallerRuns で取りこぼさず実行し、
    // 飽和回数をメトリクスに残す）に載せる
    @Async("notification-fanout-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTeamMembersOnlyTransitioned(TeamMembersOnlyTransitionedEvent event) {
        Set<Long> unique = new LinkedHashSet<>(event.removedSupporterUserIds());
        unique.addAll(event.removedGuestUserIds());
        List<Long> recipients = new ArrayList<>(unique);
        String teamName = event.teamName() != null ? event.teamName() : event.teamSlug();
        String actionUrl = "/teams/" + event.teamSlug();
        for (int from = 0; from < recipients.size(); from += CHUNK_SIZE) {
            List<Long> chunk = recipients.subList(from, Math.min(from + CHUNK_SIZE, recipients.size()));
            try {
                notificationBulkFanoutService.insertAndDispatchChunk(messages(chunk, teamName),
                        NOTIFICATION_TYPE, NotificationPriority.NORMAL, SOURCE_TYPE, event.teamId(),
                        NotificationScopeType.PERSONAL, null, actionUrl, event.actorUserId(), null);
            } catch (RuntimeException e) {
                meterRegistry.counter(FAILURE_METRIC).increment(chunk.size());
                log.error("非公開化で外した利用者への通知の作成に失敗しました: teamId={}, from={}, size={}",
                        event.teamId(), from, chunk.size(), e);
            }
        }
    }

    private List<NotificationBulkFanoutService.RecipientMessage> messages(List<Long> chunk, String teamName) {
        Map<Long, String> locales = userLocaleCache.getLocales(chunk);
        List<NotificationBulkFanoutService.RecipientMessage> rows = new ArrayList<>(chunk.size());
        for (Long userId : chunk) {
            Locale locale = Locale.forLanguageTag(locales.getOrDefault(userId, "ja"));
            String title = messageSource.getMessage("notification.team.membersOnlyRemoved.title",
                    new Object[]{teamName}, teamName + " から外れました", locale);
            String body = messageSource.getMessage("notification.team.membersOnlyRemoved.body", null,
                    "チームの公開範囲が「メンバー限定」に変わったため、サポーター（ゲスト）としての登録が解除されました。", locale);
            rows.add(new NotificationBulkFanoutService.RecipientMessage(userId, title, body));
        }
        return rows;
    }
}
