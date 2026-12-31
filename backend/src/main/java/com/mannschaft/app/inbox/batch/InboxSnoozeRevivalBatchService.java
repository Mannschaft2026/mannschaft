package com.mannschaft.app.inbox.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.inbox.InboxNotificationTypes;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.entity.InboxItemStateEntity;
import com.mannschaft.app.inbox.repository.InboxItemStateRepository;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.notification.service.NotificationSnoozeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.context.MessageSource;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * F04.11 Phase3 ②：スヌーズ復帰 push 再通知バッチ。
 *
 * <p>5 分毎に <b>全ユーザー横断</b>で「復帰期限到来かつ未通知かつ非アーカイブ」の {@code inbox_item_states} を拾い、
 * 本人へ push（WebSocket＋Web Push）する。push は <b>1 度だけ</b>送り、{@code snooze_notified_at} に時刻を刻む。
 * 設計書: docs/features/F04.11_notification_inbox/03_business_logic.md §5。</p>
 *
 * <h2>送り方（ソース別）</h2>
 * <ul>
 *   <li><b>NOTIFICATION</b>（CMP-261231-2120）: 元の通知の行を、通知ドメインの窓口
 *       {@link NotificationSnoozeService#redeliverIfUnread} で送り直す（元の題名・行き先。通知の行は増やさない）。
 *       スヌーズ中に既読になった（用が済んだ）もの・行が無いものは、送らずに完了扱いにする。</li>
 *   <li><b>それ以外</b>（TODO など通知の行を持たないソース）: 専用種別 {@link InboxNotificationTypes#INBOX_SNOOZE_REVIVAL}
 *       の通知を {@link NotificationHelper#notify} で発行する（設計書 §5 の方針 2）。この種別は
 *       {@code NotificationInboxAdapter.fetch} で <b>インボックス集約から除外</b>するため、ベル/通知一覧には催促として出るが、
 *       受信箱には元のスヌーズ項目が復帰するのみで <b>新規カードを生まない</b>（自己増殖の防止）。</li>
 * </ul>
 *
 * <h2>1 度だけ・打ち切らない</h2>
 * <p>各行は送る前に {@link InboxItemStateRepository#claimRevival} で原子的に取り、取れた行だけを送る。成否に関わらず
 * 再送しない（best-effort 1 回）。取った行は次の取得に出ないので、対象が無くなるまで繰り返し読む。1 件も取れない回が
 * あれば止める（書き込みに失敗し続ける行で回り続けない。残りは次の 5 分後）。</p>
 *
 * <h2>スケジュール</h2>
 * <ul>
 *   <li>5 分毎（{@code 0 *​/5 * * * *} JST）。スヌーズ復帰の「そろそろ」は分単位の即時性で十分。</li>
 *   <li>{@link SchedulerLock} により複数インスタンス起動時の重複実行を防ぐ。</li>
 * </ul>
 *
 * <p>{@code @Transactional} は付けない（push は best-effort の外部 I/O を含み、トランザクション内で
 * 長時間ロックを保持しないため）。各行の取得は {@code claimRevival} 自身の短いトランザクションで確定する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InboxSnoozeRevivalBatchService {

    /** 1 度に読む件数（メモリの上限）。対象が無くなるまで繰り返し読む。 */
    private static final int BATCH_LIMIT = 500;

    /** 復帰 push のタイトル（ロケール鍵。日本語はフォールバック用デフォルト値）。 */
    private static final String PUSH_TITLE_KEY = "notification.inbox.snoozeRevival.title";
    private static final String PUSH_TITLE_DEFAULT = "あとで見るがそろそろ";

    /** 復帰 push の本文（ロケール鍵。日本語はフォールバック用デフォルト値）。 */
    private static final String PUSH_BODY_KEY = "notification.inbox.snoozeRevival.body";
    private static final String PUSH_BODY_DEFAULT = "スヌーズした通知の時間になりました。インボックスで確認しましょう。";

    /** 復帰 push のタップ遷移先（受信箱へ）。 */
    private static final String ACTION_URL = "/inbox";

    /**
     * 通知の {@code source_type}。{@code ReferenceType} に解決できない種別のため、
     * {@code NotificationService} の visibility ガードは fail-soft で通過する
     * （元項目の可視性はスヌーズ時に検証済み）。
     */
    private static final String PUSH_SOURCE_TYPE = "INBOX_REVIVAL";

    private final InboxItemStateRepository itemStateRepository;
    private final NotificationHelper notificationHelper;
    private final NotificationSnoozeService notificationSnoozeService;
    private final MessageSource messageSource;
    private final UserLocaleCache userLocaleCache;

    /**
     * 復帰期限到来済みのスヌーズ項目へ復帰 push を送る（5 分毎・JST）。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。スヌーズ復帰通知の再送。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @BatchEndpoint(name = "inbox-snooze-revival", description = "スヌーズ復帰期限到来の通知へ push 再通知を 5 分毎に 1 度だけ送る")
    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Tokyo")
    @SchedulerLock(name = "inboxSnoozeRevivalBatch", lockAtMostFor = "PT15M", lockAtLeastFor = "PT10S")
    public void run() {
        LocalDateTime now = LocalDateTime.now();
        int claimed = 0;
        int sent = 0;
        while (true) {
            List<InboxItemStateEntity> due =
                    itemStateRepository.findDueForRevival(now, PageRequest.of(0, BATCH_LIMIT));
            Map<Long, String> locales = resolveLocales(due);
            int claimedInRound = 0;
            for (InboxItemStateEntity row : due) {
                if (!claim(row, now)) {
                    continue;
                }
                claimedInRound++;
                if (deliver(row, locales)) {
                    sent++;
                }
            }
            claimed += claimedInRound;
            if (due.size() < BATCH_LIMIT || claimedInRound == 0) {
                break;
            }
        }
        if (claimed > 0) {
            log.info("[InboxSnoozeRevivalBatch] 完了: 送信={}/{}件", sent, claimed);
        }
    }

    /** 送る権利を取る。書き込みに失敗した行は送らずに残し、他の行を続ける（次回また対象になる）。 */
    private boolean claim(InboxItemStateEntity row, LocalDateTime now) {
        try {
            return itemStateRepository.claimRevival(row.getId(), row.getUserId(), now) == 1;
        } catch (RuntimeException ex) {
            log.error("[InboxSnoozeRevivalBatch] 復帰 push の確保に失敗: userId={}, sourceType={}, sourceId={}",
                    row.getUserId(), row.getSourceType(), row.getSourceId(), ex);
            return false;
        }
    }

    private boolean deliver(InboxItemStateEntity row, Map<Long, String> locales) {
        try {
            if (row.getSourceType() == InboxSourceType.NOTIFICATION) {
                return notificationSnoozeService.redeliverIfUnread(row.getUserId(), row.getSourceId());
            }
            Locale locale = Locale.forLanguageTag(locales.getOrDefault(row.getUserId(), "ja"));
            // 専用種別で push（通知行は作るが、インボックス受信箱からは除外される）。
            notificationHelper.notify(
                    row.getUserId(),
                    InboxNotificationTypes.INBOX_SNOOZE_REVIVAL,
                    messageSource.getMessage(PUSH_TITLE_KEY, null, PUSH_TITLE_DEFAULT, locale),
                    messageSource.getMessage(PUSH_BODY_KEY, null, PUSH_BODY_DEFAULT, locale),
                    PUSH_SOURCE_TYPE,
                    null,                              // sourceId: 集約行を生まないため持たない
                    NotificationScopeType.PERSONAL,
                    null,                              // scopeId: 個人スコープ
                    ACTION_URL,
                    null);                             // actorId: システムトリガー
            return true;
        } catch (RuntimeException ex) {
            // 症状を隠さない: 失敗した事実は必ずログに残す。送る前に確保済みなので再試行しない（best-effort 1 回）。
            // 恒久失敗のサブスク失効掃除は WebPushService の 410/404 deleteByEndpoint に委譲する。
            log.error("[InboxSnoozeRevivalBatch] 復帰 push 失敗(best-effort・再試行しない): "
                            + "userId={}, sourceType={}, sourceId={}",
                    row.getUserId(), row.getSourceType(), row.getSourceId(), ex);
            return false;
        }
    }

    /** 総称文で知らせる行（通知以外のソース）の受信者の locale を一括解決する（N+1 防止。失敗時は既定 locale で継続）。 */
    private Map<Long, String> resolveLocales(List<InboxItemStateEntity> due) {
        List<Long> userIds = due.stream()
                .filter(row -> row.getSourceType() != InboxSourceType.NOTIFICATION)
                .map(InboxItemStateEntity::getUserId).toList();
        if (userIds.isEmpty()) {
            return Map.of();
        }
        try {
            return userLocaleCache.getLocales(userIds);
        } catch (Exception e) {
            log.warn("locale 一括解決に失敗（既定 locale で継続）: error={}", e.getMessage());
            return Map.of();
        }
    }
}
