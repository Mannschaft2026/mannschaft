package com.mannschaft.app.family.service;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.family.event.EventEndReminderDueEvent;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.service.NotificationDispatchService;
import com.mannschaft.app.notification.service.NotificationService;
import com.mannschaft.app.role.repository.UserRoleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * イベント終了後解散通知リマインドバッチサービス。F03.12 §16。
 *
 * <p>イベント予定終了後も主催者が解散通知を送り忘れるケースに対応する。
 * 5分間隔でバッチを実行し、終了時刻からの経過時間に応じて3段階のエスカレーション通知を主催者に送る。</p>
 *
 * <ul>
 *   <li>1回目 (30〜60分超): priority=NORMAL。主催者のみに通知。</li>
 *   <li>2回目 (60〜90分超): priority=HIGH。主催者のみに通知。</li>
 *   <li>3回目 (90分超): priority=URGENT。主催者 + チームの全 ADMIN に通知。</li>
 * </ul>
 *
 * <p>{@code care.dismissal-reminder.enabled=false} でテスト時に無効化できる。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "care.dismissal-reminder.enabled", havingValue = "true")
public class EventEndReminderBatchService {

    /** 1回目リマインドの基準（終了から30分超） */
    private static final int REMINDER_1_MINUTES = 30;

    /** 2回目リマインドの基準（終了から60分超） */
    private static final int REMINDER_2_MINUTES = 60;

    /** 3回目リマインドの基準（終了から90分超） */
    private static final int REMINDER_3_MINUTES = 90;

    /** リマインド上限回数 */
    private static final int MAX_REMINDER_COUNT = 3;

    /** バッチ開始時の粗フィルタ基準（最小経過分 = 1回目の基準） */
    private static final int MINIMUM_ELAPSED_MINUTES = REMINDER_1_MINUTES;

    /**
     * 鮮度の下限（時間）。終了からこれより古いイベントはリマインド対象にしない。
     *
     * <p>段階リマインドは終了から {@value REMINDER_3_MINUTES} 分以内で完結する設計であり、
     * それを大きく過ぎたイベントを今さらエスカレーションしても意味が無い。
     * 一方、短時間の障害停止（数時間）からの復帰では取りこぼしたくないため、
     * 段階の完結時間より十分長い 24 時間を下限とする。</p>
     *
     * <p>この下限が無いと、バッチが長く走らなかった後の再開時に、
     * とうに終わった過去イベントの主催者へリマインドが 3 回飛び、
     * 最後には管理者への緊急通知まで発火する。</p>
     */
    private static final int STALE_AFTER_HOURS = 24;

    /** チームスコープ識別子 */
    private static final String SCOPE_TYPE_TEAM = "TEAM";

    /** ADMINロール名 */
    private static final String ROLE_ADMIN = "ADMIN";

    private final EventRepository eventRepository;
    private final NotificationService notificationService;
    private final NotificationDispatchService dispatchService;
    private final UserRoleRepository userRoleRepository;
    private final ApplicationEventPublisher eventPublisher;

    /** Issue #2715 CMP-055 ロットC-2: 受信者 locale 別に通知本文を組み立てるための依存。 */
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;

    // =========================================================
    // スケジュールバッチ（5分間隔）
    // =========================================================

    /**
     * 解散通知リマインドバッチ。5分間隔で実行する。
     *
     * <p>以下の条件を満たすイベントを対象に段階的リマインドを送信する:</p>
     * <ul>
     *   <li>dismissal_notification_sent_at IS NULL（未解散）</li>
     *   <li>schedules.end_at が現在時刻より前（終了時刻を過ぎている）</li>
     *   <li>organizer_reminder_sent_count が {@value MAX_REMINDER_COUNT} 未満</li>
     *   <li>終了時刻から {@value MINIMUM_ELAPSED_MINUTES} 分以上経過</li>
     *   <li><b>終了時刻が {@value STALE_AFTER_HOURS} 時間以内（古すぎるものは対象外）</b></li>
     * </ul>
     *
     * <p>冪等性: 同一イベントに対して1回のバッチ実行で複数回通知しない。
     * カウント値を確認してから段階を判定する。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_FAMILY_CARE_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "止まるのは解散リマインドの送信のみでイベント本体の状態は書き換えない。再開時に過去分を一斉送信しないことはクエリ側の鮮度下限（終了から 24 時間以内のみ対象）で保証している")
    // TODO: familyドメインがeventドメイン（EventRepository）とroleドメイン（UserRoleRepository）をまたいでいる。将来はEventQueryServiceとUserRoleQueryServiceのAPI呼び出し経由で分離予定。Phase1-E: 2026-05-09
    @BatchEndpoint(name = "family-event-end-reminder", description = "未解散イベントの解散リマインドを 5 分毎にエスカレーション送信する")
    @Scheduled(fixedDelay = 300_000) // 5分間隔
    // 起動間隔は 5 分（fixedDelay）。処理は未解散イベントへのエスカレーション通知で通常は数秒。間隔の 3 倍を上限とする。
    @SchedulerLock(name = "familyEventEndReminder", lockAtLeastFor = "PT30S", lockAtMostFor = "PT15M")
    @Transactional
    public void runEndReminderCheck() {
        log.debug("解散通知リマインドバッチ開始");

        LocalDateTime now = LocalDateTime.now();
        // 最低 MINIMUM_ELAPSED_MINUTES 分経過したイベントのみを対象とする粗フィルタ（上限）
        LocalDateTime cutoff = now.minusMinutes(MINIMUM_ELAPSED_MINUTES);
        // 古すぎるイベントを除外する下限。これが無いと停止明けに過去分を一斉送信する。
        LocalDateTime staleBefore = now.minusHours(STALE_AFTER_HOURS);

        List<EventEntity> targets =
                eventRepository.findDismissalReminderTargets(now, cutoff, staleBefore, MAX_REMINDER_COUNT);

        if (targets.isEmpty()) {
            log.debug("解散通知リマインド: 対象イベントなし");
            return;
        }

        int processedCount = 0;
        for (EventEntity event : targets) {
            try {
                boolean processed = processReminderForEvent(event, now);
                if (processed) processedCount++;
            } catch (Exception e) {
                log.warn("解散通知リマインド処理中にエラー: eventId={}, error={}",
                        event.getId(), e.getMessage(), e);
            }
        }

        log.debug("解散通知リマインドバッチ完了: 候補={}, 送信={}", targets.size(), processedCount);
    }

    // =========================================================
    // 業務コミット後の配送入口（Issue #2990 L6）
    // =========================================================

    /**
     * 解散リマインドを実配送する。{@code EventEndReminderDeliveryListener}（{@code AFTER_COMMIT}）専用の入口。
     *
     * <h2>なぜ配送コードをリスナー側へ移設しないのか</h2>
     * <p>本文の組み立てには {@link EventRepository}（event ドメイン）と
     * {@link UserRoleRepository}（role ドメイン）が要る。これらは family ドメインからのクロスドメイン
     * 直接注入であり、本クラス冒頭の TODO のとおり既知の負債として据え置かれている。
     * 配送コードを新クラスへ移すと、その既存違反が<b>新規違反として</b>
     * クロスドメイン Repository 番人（D-3）の凍結ストアに登録される
     * （凍結ストアはクラス名キーのため）。したがって #2990 の他ロットと同じく
     * 「通知クラス自体は触らず<b>呼び出し位置だけ</b>を {@code AFTER_COMMIT} へ移す」方針を取り、
     * 配送コードは本クラスに残したまま、業務TXの外から呼び直す入口だけを公開する。</p>
     *
     * <h2>トランザクション</h2>
     * <p>{@code @Transactional} を宣言しない。呼び出し元のリスナーは {@code AFTER_COMMIT} かつ
     * {@code @Async} であり、業務トランザクションは既に閉じている。
     * {@code notificationService.createNotification} が自前で {@code @Transactional} を持つため、
     * 通知 1 件ごとに独立したトランザクションで確定する。</p>
     *
     * @param eventId 対象イベントID
     * @param stage   リマインド段階（0＝1回目 / 1＝2回目 / 2＝3回目）
     */
    public void deliverReminder(Long eventId, int stage) {
        if (eventId == null) {
            return;
        }
        EventEntity event = eventRepository.findById(eventId).orElse(null);
        if (event == null) {
            // 業務TXでコミットされたはずのイベントが引けない＝異常。握りつぶさず ERROR で残す。
            log.error("解散通知リマインドの配送中止: イベントを読み直せませんでした: eventId={}, stage={}",
                    eventId, stage);
            return;
        }
        sendReminderByCount(event, stage);
    }

    // =========================================================
    // プライベートヘルパー
    // =========================================================

    /**
     * 1イベントに対してリマインドの段階判定・送信を行う。
     *
     * <p>冪等性確保のため、現在のリマインド送信回数（{@code organizerReminderSentCount}）と
     * 終了時刻からの経過時間を照合し、次の段階のリマインドのみを送信する。</p>
     *
     * @param event イベントエンティティ
     * @param now   現在日時
     * @return リマインドを送信した場合 true
     */
    private boolean processReminderForEvent(EventEntity event, LocalDateTime now) {
        // スケジュール終了時刻を EventEntity から直接取得できないため、
        // リポジトリ取得時にすでにフィルタ済みのイベントを対象とする。
        // 終了時刻は粗フィルタで保証済み。イベントのリマインド回数で段階判定する。

        int currentCount = event.getOrganizerReminderSentCount() != null
                ? event.getOrganizerReminderSentCount().intValue() : 0;

        // 次に送るべきリマインドの段階を確認
        // 段階判定: count=0 → 1回目、count=1 → 2回目、count=2 → 3回目
        // 経過時間は cutoff フィルタで保証済み（30分以上経過）
        // ただしリマインドカウントが段階と一致しない場合はスキップ（冪等性）
        if (currentCount >= MAX_REMINDER_COUNT) {
            // 上限到達済みはスキップ（リポジトリクエリで除外済みのはずだが念のため）
            return false;
        }

        // カウントインクリメント（ドメインメソッド経由）
        event.incrementOrganizerReminder();
        eventRepository.save(event);

        // 段階に応じた通知の配送要求（Issue #2990 L6）。業務TX内では publish だけに留める。
        // 実配送は commit 後に EventEndReminderDeliveryListener が deliverReminder を呼んで行う。
        eventPublisher.publishEvent(new EventEndReminderDueEvent(event.getId(), currentCount));

        return true;
    }

    /**
     * リマインド送信回数（段階）に応じた通知を送信する。
     *
     * @param event        イベントエンティティ
     * @param currentCount 現在のリマインド送信回数（0〜2）
     */
    private void sendReminderByCount(EventEntity event, int currentCount) {
        Long eventId = event.getId();
        String eventLabel = resolveEventLabel(event);
        Long createdBy = event.getCreatedBy();

        // Issue #2715 CMP-055 ロットC-2: 主催者向け通知は主催者 locale で組み立てる。
        Locale organizerLocale = createdBy != null
                ? Locale.forLanguageTag(userLocaleCache.getLocale(createdBy))
                : Locale.forLanguageTag("ja");

        switch (currentCount) {
            case 0 -> {
                // 1回目: priority=NORMAL。主催者のみ。
                String title = messageSource.getMessage(
                        "notification.event.dismissalReminder.stage1.title", null,
                        "解散通知を忘れていませんか？", organizerLocale);
                String body = messageSource.getMessage(
                        "notification.event.dismissalReminder.stage1.body", new Object[]{eventLabel},
                        "「" + eventLabel + "」の終了予定時刻を過ぎています。解散通知を送信してください。", organizerLocale);
                sendReminderNotification(createdBy, event, eventId, eventLabel,
                        title, body, NotificationPriority.NORMAL);
                log.info("解散通知リマインド1回目送信: eventId={}, createdBy={}", eventId, createdBy);
            }
            case 1 -> {
                // 2回目: priority=HIGH。主催者のみ。保護者が心配しています。
                String title = messageSource.getMessage(
                        "notification.event.dismissalReminder.stage2.title", null,
                        "⚠️ 解散通知が未送信です（保護者が心配しています）", organizerLocale);
                String body = messageSource.getMessage(
                        "notification.event.dismissalReminder.stage2.body", new Object[]{eventLabel},
                        "「" + eventLabel + "」終了から時間が経過しています。保護者が心配しています。解散通知を送ってください。",
                        organizerLocale);
                sendReminderNotification(createdBy, event, eventId, eventLabel,
                        title, body, NotificationPriority.HIGH);
                log.info("解散通知リマインド2回目送信: eventId={}, createdBy={}", eventId, createdBy);
            }
            case 2 -> {
                // 3回目: priority=URGENT。主催者 + チームADMIN全員。
                String title = messageSource.getMessage(
                        "notification.event.dismissalReminder.stage3.title", null,
                        "🚨 解散通知が未送信です（至急）", organizerLocale);
                String body = messageSource.getMessage(
                        "notification.event.dismissalReminder.stage3.body", new Object[]{eventLabel},
                        "「" + eventLabel + "」終了から長時間経過しています。チームADMINにも通知しました。至急対応してください。",
                        organizerLocale);
                sendReminderNotification(createdBy, event, eventId, eventLabel,
                        title, body, NotificationPriority.URGENT);
                // チームADMIN全員にも送信（ADMIN ごとの locale で本文を組み立て直す）
                sendAdminReminders(event, eventId, eventLabel);
                log.info("解散通知リマインド3回目送信: eventId={}, createdBy={}", eventId, createdBy);
            }
            default -> log.warn("想定外のリマインドカウント: eventId={}, count={}", eventId, currentCount);
        }
    }

    /**
     * チームの全 ADMIN（主催者を除く）にリマインド通知を送信する。
     *
     * <p>3回目リマインド時のみ呼び出される。主催者には既に通知済みのため除外する。</p>
     *
     * @param event      イベントエンティティ（scopeId = チームID）
     * @param eventId    イベントID
     * @param eventLabel イベント表示名
     */
    private void sendAdminReminders(EventEntity event, Long eventId, String eventLabel) {
        // チームスコープのイベントのみ ADMIN 全員に通知
        if (!SCOPE_TYPE_TEAM.equals(event.getScopeType().name())) {
            log.debug("チームスコープ以外のイベントはADMIN通知をスキップ: eventId={}, scopeType={}",
                    eventId, event.getScopeType());
            return;
        }

        Long teamId = event.getScopeId();
        List<Long> adminUserIds = userRoleRepository.findUserIdsByTeamIdAndRoleName(teamId, ROLE_ADMIN);

        // Issue #2715 CMP-055 ロットC-2 / AC-3: ADMIN の locale をバルク解決する（N+1 防止）。
        Map<Long, String> locales = userLocaleCache.getLocales(adminUserIds);

        // 主催者は既に送信済みのため除外
        Long createdBy = event.getCreatedBy();
        for (Long adminUserId : adminUserIds) {
            if (adminUserId.equals(createdBy)) continue;

            Locale locale = Locale.forLanguageTag(locales.getOrDefault(adminUserId, "ja"));
            String title = messageSource.getMessage(
                    "notification.event.dismissalReminder.stage3.title", null,
                    "🚨 解散通知が未送信です（至急）", locale);
            String body = messageSource.getMessage(
                    "notification.event.dismissalReminder.stage3.body", new Object[]{eventLabel},
                    "「" + eventLabel + "」終了から長時間経過しています。チームADMINにも通知しました。至急対応してください。",
                    locale);
            sendReminderNotification(adminUserId, event, eventId, eventLabel, title, body, NotificationPriority.URGENT);
            log.debug("ADMIN向け解散通知リマインド送信: eventId={}, adminUserId={}", eventId, adminUserId);
        }
    }

    /**
     * リマインド通知を作成・配信する。
     *
     * <p>F03.12 Phase11: 通知の {@code actionUrl} に teamId を含めることで、
     * 通知センターからチームのイベント詳細ページへ deep link できるようにする。
     * チームスコープでないイベントは従来通りの URL を使用する。</p>
     *
     * @param targetUserId 通知先ユーザーID（null の場合はスキップ）
     * @param event        イベントエンティティ（actionUrl 構築用）
     * @param eventId      イベントID
     * @param eventLabel   イベント表示名（現状未使用、将来の本文埋め込み用に保持）
     * @param title        通知タイトル
     * @param body         通知本文
     * @param priority     通知優先度
     */
    private void sendReminderNotification(Long targetUserId, EventEntity event, Long eventId,
                                           @SuppressWarnings("unused") String eventLabel,
                                           String title, String body, NotificationPriority priority) {
        if (targetUserId == null) {
            log.warn("解散通知リマインドの送信先ユーザーIDが null: eventId={}", eventId);
            return;
        }

        NotificationEntity notification = notificationService.createNotification(
                targetUserId,
                "EVENT_DISMISSAL_REMINDER",
                priority,
                title, body,
                "EVENT", eventId,
                NotificationScopeType.PERSONAL, targetUserId,
                buildEventActionUrl(event, eventId), null);

        dispatchService.dispatch(notification);
    }

    /**
     * イベント詳細への deep link URL を構築する。F03.12 Phase11。
     *
     * <p>チームスコープのイベントは {@code /teams/{teamId}/events/{eventId}}、
     * それ以外は {@code /events/{eventId}/dismissal} を返す（従来動作の保持）。</p>
     *
     * @param event   イベントエンティティ
     * @param eventId イベントID
     * @return actionUrl 文字列
     */
    private String buildEventActionUrl(EventEntity event, Long eventId) {
        if (event.getScopeType() == EventScopeType.TEAM && event.getScopeId() != null) {
            return "/teams/" + event.getScopeId() + "/events/" + eventId;
        }
        return "/events/" + eventId + "/dismissal";
    }

    /**
     * イベントの表示ラベルを解決する。subtitle が設定されていれば使用し、なければ slug を使用する。
     *
     * @param event イベントエンティティ
     * @return イベント表示ラベル（非 null）
     */
    private String resolveEventLabel(EventEntity event) {
        String subtitle = event.getSubtitle();
        return (subtitle != null && !subtitle.isBlank()) ? subtitle : event.getSlug();
    }
}
