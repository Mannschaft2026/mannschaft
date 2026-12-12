package com.mannschaft.app.family.service;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.event.entity.EventRsvpResponseEntity;
import com.mannschaft.app.event.event.EventCareNotificationTriggerEvent;
import com.mannschaft.app.event.repository.EventCheckinRepository;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventRsvpResponseRepository;
import com.mannschaft.app.family.CareCategory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ケア対象者の2段階不在アラートバッチサービス。F03.12 Phase4。
 *
 * <p>3分間隔で以下の2段階チェックを実行する。</p>
 * <ul>
 *   <li>第1段階 ({@link #runNoContactCheck()}): ソフト確認通知（NO_CONTACT_CHECK）</li>
 *   <li>第2段階 ({@link #runAbsentAlertCheck()}): 正式不在アラート（ABSENT_ALERT）</li>
 * </ul>
 *
 * <p>Phase8 §15 遅刻連絡対応: {@code expectedArrivalMinutesLate} が設定されている場合は
 * カットオフ時刻を遅刻分だけ後ろにずらし、実際の想定到着時刻を基準にアラートを送信する。</p>
 *
 * <p>{@code care.absent-alert.enabled=false} でテスト時に無効化できる。</p>
 *
 * <h2>通知はバッチTXのコミット後（CMP-261002-1603）</h2>
 * <p>是正前はバッチ全体の {@code @Transactional} の内側から {@code CareEventNotificationService} の
 * 送信メソッドを同期で呼んでおり、通知と冪等ログがバッチ1回ぶん丸ごと1トランザクションに載っていた。
 * 1件の失敗で rollback-only が立つと、その回に送った全アラートの冪等ログが巻き戻る一方で
 * 非同期の配信（Push / WebSocket）は既に走っているため、次の回（3分後）に同じ通知が再送されていた。
 * 是正後は送信対象をイベントごとに集めて {@link EventCareNotificationTriggerEvent}
 * （{@code NO_CONTACT_CHECK} / {@code ABSENT_ALERT}）を publish するだけに留め、実送信は
 * {@code EventCareNotificationTriggerListener}（{@code AFTER_COMMIT}）がケア対象者1人ずつ
 * {@code CareEventNotificationService} を呼んで行う（ケア対象者ごとに独立したトランザクション）。
 * 冪等チェックは {@code CareEventNotificationService} が送信と同じトランザクションで行うため、
 * AFTER_COMMIT へ移しても二重送信は起きない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "care.absent-alert.enabled", matchIfMissing = true)
public class CareAbsentAlertBatchService {

    /**
     * ケアカテゴリ別の第1段階通知タイミング（分）。
     * イベント開始からこの分数以上経過したときにソフト確認通知を送る。
     */
    private static final Map<CareCategory, Integer> SOFT_CHECK_MINUTES = Map.of(
            CareCategory.MINOR,            10,
            CareCategory.ELDERLY,           5,
            CareCategory.DISABILITY_SUPPORT, 5,
            CareCategory.GENERAL_FAMILY,   15
    );

    /**
     * ケアカテゴリ別の第2段階通知タイミング（分）。
     * イベント開始からこの分数以上経過したときに正式不在アラートを送る。
     */
    private static final Map<CareCategory, Integer> ABSENT_ALERT_MINUTES = Map.of(
            CareCategory.MINOR,            30,
            CareCategory.ELDERLY,          15,
            CareCategory.DISABILITY_SUPPORT, 15,
            CareCategory.GENERAL_FAMILY,   45
    );

    /** RSVP 回答の「参加予定」を表す文字列値。 */
    private static final String RESPONSE_ATTENDING = "ATTENDING";

    /**
     * 全カテゴリのうち soft_check_minutes の最小値。
     * これ以上経過したイベントのみをクエリ対象にする粗フィルタとして使用する。
     */
    private static final int MIN_SOFT_CHECK_MINUTES = 5;

    /**
     * 全カテゴリのうち absent_alert_minutes の最小値（粗フィルタ用）。
     */
    private static final int MIN_ABSENT_ALERT_MINUTES = 15;

    private final EventRepository eventRepository;
    private final EventRsvpResponseRepository rsvpResponseRepository;
    private final EventCheckinRepository eventCheckinRepository;
    private final CareLinkService careLinkService;
    /** CMP-261002-1603: 通知はバッチTXのコミット後に配送リスナーが送る（ここでは publish だけ）。 */
    private final ApplicationEventPublisher eventPublisher;

    // =========================================================
    // スケジュールバッチ（3分間隔）
    // =========================================================

    /**
     * 第1段階: ソフト確認通知（NO_CONTACT_CHECK）バッチ。
     *
     * <p>進行中イベントで ATTENDING かつ未チェックイン のケア対象者を検索し、
     * カテゴリ別の soft_check_minutes 以上経過していれば通知を送信する。</p>
     *
     * <p>Phase8 §15 遅刻連絡対応: expectedArrivalMinutesLate が設定されている場合は
     * カットオフを遅刻分だけ後ろにずらす（例: MINOR・10分ベース・遅刻30分申告 → 開始40分後に通知）。
     * N+1 防止のため、イベントのアクティブ RSVP をメモリマップに一括キャッシュする。</p>
     *
     * <p>送信対象は {@link EventCareNotificationTriggerEvent} として publish し、冪等チェックと送信は
     * コミット後の配送リスナーから呼ばれる {@link CareEventNotificationService} が行う。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_FAMILY_CARE_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "止まるのはソフト確認通知のみで DB は書き換わらない。見守り機能を閉じている間は利用者に通知の期待が生じないため、閉栓は運用上の明示的な判断として扱える")
    // TODO: familyドメインとeventドメインをまたいでいる（EventRepository・EventRsvpResponseRepository・EventCheckinRepositoryを直接参照）。将来はEventQueryServiceのAPI呼び出し経由で分離予定。Phase1-E: 2026-05-09
    @BatchEndpoint(name = "family-care-no-contact-check", description = "ケア対象者の未連絡を 3 分毎にソフト確認通知する")
    @Scheduled(fixedDelay = 180_000)
    // 起動間隔は 3 分（fixedDelay）。処理は未連絡ケア対象者への通知送出で通常は数秒。通知先が集中した場合を見込み間隔の 3 倍強を上限とする。
    @SchedulerLock(name = "familyCareNoContactCheck", lockAtLeastFor = "PT30S", lockAtMostFor = "PT10M")
    @Transactional
    public void runNoContactCheck() {
        log.debug("NO_CONTACT_CHECK バッチ開始");
        LocalDateTime now = LocalDateTime.now();

        // 全カテゴリの最小タイミングより経過したイベントを一括取得
        LocalDateTime softCutoff = now.minusMinutes(MIN_SOFT_CHECK_MINUTES);
        List<Long> activeEventIds = eventRepository.findActiveEventIdsStartedBefore(now, softCutoff);
        if (activeEventIds.isEmpty()) {
            log.debug("NO_CONTACT_CHECK: 対象イベントなし");
            return;
        }

        // 遅刻連絡なし（遅刻連絡がないもの）と遅刻連絡あり（遅刻オフセット考慮が必要なもの）の両方を処理する
        // N+1 防止: 対象イベントの全 RSVP（ATTENDING）を一括取得しメモリマップ化する
        List<EventRsvpResponseEntity> allCandidates =
                rsvpResponseRepository.findByEventIdInAndResponse(activeEventIds, RESPONSE_ATTENDING);
        Map<String, EventRsvpResponseEntity> rsvpMap = buildRsvpMap(allCandidates);

        Map<Long, List<Long>> targetsByEvent = new LinkedHashMap<>();
        for (EventRsvpResponseEntity rsvp : allCandidates) {
            try {
                AlertTarget target = processNoContactCheck(rsvp, now, rsvpMap);
                if (target != null) {
                    targetsByEvent.computeIfAbsent(target.eventId(), k -> new ArrayList<>()).add(target.userId());
                }
            } catch (Exception e) {
                log.warn("NO_CONTACT_CHECK 処理中にエラー: eventId={}, userId={}, error={}",
                        rsvp.getEventId(), rsvp.getUserId(), e.getMessage(), e);
            }
        }
        publishTriggers(EventCareNotificationTriggerEvent.Kind.NO_CONTACT_CHECK, targetsByEvent);
        log.debug("NO_CONTACT_CHECK バッチ完了: 候補件数={}, 送信対象イベント数={}", allCandidates.size(), targetsByEvent.size());
    }

    /**
     * 第2段階: 正式不在アラート（ABSENT_ALERT）バッチ。
     *
     * <p>進行中イベントで ATTENDING かつ未チェックイン のケア対象者を検索し、
     * カテゴリ別の absent_alert_minutes 以上経過していれば正式不在アラートを送信する。</p>
     *
     * <p>Phase8 §15 遅刻連絡対応: expectedArrivalMinutesLate が設定されている場合は
     * カットオフを遅刻分だけ後ろにずらす。
     * N+1 防止のため、イベントのアクティブ RSVP をメモリマップに一括キャッシュする。</p>
     *
     * <p>送信対象は {@link EventCareNotificationTriggerEvent} として publish し、冪等チェックと送信は
     * コミット後の配送リスナーから呼ばれる {@link CareEventNotificationService} が行う。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_FAMILY_CARE_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "止まるのは不在アラート通知のみで DB は書き換わらない。見守り機能を閉じている間は利用者に通知の期待が生じないため、閉栓は運用上の明示的な判断として扱える")
    // TODO: familyドメインとeventドメインをまたいでいる（EventRepository・EventRsvpResponseRepository・EventCheckinRepositoryを直接参照）。将来はEventQueryServiceのAPI呼び出し経由で分離予定。Phase1-E: 2026-05-09
    @BatchEndpoint(name = "family-care-absent-alert", description = "ケア対象者の正式不在アラートを 3 分毎に送信する")
    @Scheduled(fixedDelay = 180_000)
    // 起動間隔は 3 分（fixedDelay）。処理は不在アラートの送出で通常は数秒。間隔の 3 倍強を上限とする。
    @SchedulerLock(name = "familyCareAbsentAlert", lockAtLeastFor = "PT30S", lockAtMostFor = "PT10M")
    @Transactional
    public void runAbsentAlertCheck() {
        log.debug("ABSENT_ALERT バッチ開始");
        LocalDateTime now = LocalDateTime.now();

        LocalDateTime alertCutoff = now.minusMinutes(MIN_ABSENT_ALERT_MINUTES);
        List<Long> activeEventIds = eventRepository.findActiveEventIdsStartedBefore(now, alertCutoff);
        if (activeEventIds.isEmpty()) {
            log.debug("ABSENT_ALERT: 対象イベントなし");
            return;
        }

        // N+1 防止: 対象イベントの全 RSVP（ATTENDING）を一括取得しメモリマップ化する
        List<EventRsvpResponseEntity> allCandidates =
                rsvpResponseRepository.findByEventIdInAndResponse(activeEventIds, RESPONSE_ATTENDING);
        Map<String, EventRsvpResponseEntity> rsvpMap = buildRsvpMap(allCandidates);

        Map<Long, List<Long>> targetsByEvent = new LinkedHashMap<>();
        for (EventRsvpResponseEntity rsvp : allCandidates) {
            try {
                AlertTarget target = processAbsentAlertCheck(rsvp, now, rsvpMap);
                if (target != null) {
                    targetsByEvent.computeIfAbsent(target.eventId(), k -> new ArrayList<>()).add(target.userId());
                }
            } catch (Exception e) {
                log.warn("ABSENT_ALERT 処理中にエラー: eventId={}, userId={}, error={}",
                        rsvp.getEventId(), rsvp.getUserId(), e.getMessage(), e);
            }
        }
        publishTriggers(EventCareNotificationTriggerEvent.Kind.ABSENT_ALERT, targetsByEvent);
        log.debug("ABSENT_ALERT バッチ完了: 候補件数={}, 送信対象イベント数={}", allCandidates.size(), targetsByEvent.size());
    }

    // =========================================================
    // プライベートヘルパー
    // =========================================================

    /**
     * 1件の RSVP が NO_CONTACT_CHECK の送信対象かを判定する。
     *
     * <p>Phase8 §15 遅刻連絡対応:
     * expectedArrivalMinutesLate が設定されている場合は、ソフト確認のカットオフを
     * 「基本分数 + 遅刻申告分数」で計算する。</p>
     *
     * @param rsvp    RSVP回答エンティティ
     * @param now     現在日時
     * @param rsvpMap イベントIDとユーザーIDをキーにした RSVP マップ（N+1 防止用）
     * @return 送信対象ならその宛先、対象外なら {@code null}
     */
    private AlertTarget processNoContactCheck(EventRsvpResponseEntity rsvp,
                                        LocalDateTime now,
                                        Map<String, EventRsvpResponseEntity> rsvpMap) {
        Long userId = rsvp.getUserId();
        Long eventId = rsvp.getEventId();

        // ケア対象者でなければスキップ
        if (!careLinkService.isUnderCare(userId)) return null;

        // チェックイン済みならスキップ
        if (eventCheckinRepository.existsByEventIdAndUserId(eventId, userId)) return null;

        // Phase8 §15: 事前欠席連絡済みは無断不着扱いしない（既に欠席意思が示されているため）
        if (rsvp.getAdvanceAbsenceReason() != null) return null;

        // カテゴリ別タイミング判定
        CareCategory category = resolveCategory(userId);
        int softMinutes = SOFT_CHECK_MINUTES.getOrDefault(category, MIN_SOFT_CHECK_MINUTES);

        // Phase8 §15: 遅刻申告がある場合はカットオフを遅刻分だけ後ろにずらす
        int lateOffset = resolveLateOffset(rsvp);
        int effectiveMinutes = softMinutes + lateOffset;
        LocalDateTime requiredCutoff = now.minusMinutes(effectiveMinutes);

        if (!isEventStartedBefore(eventId, requiredCutoff, now)) return null;

        if (lateOffset > 0) {
            log.debug("NO_CONTACT_CHECK（遅刻オフセット適用）: eventId={}, userId={}, base={}分, offset={}分, effective={}分",
                    eventId, userId, softMinutes, lateOffset, effectiveMinutes);
        }

        return new AlertTarget(eventId, userId);
    }

    /**
     * 1件の RSVP が ABSENT_ALERT の送信対象かを判定する。
     *
     * <p>Phase8 §15 遅刻連絡対応:
     * expectedArrivalMinutesLate が設定されている場合は、正式アラートのカットオフを
     * 「基本分数 + 遅刻申告分数」で計算する。</p>
     *
     * @param rsvp    RSVP回答エンティティ
     * @param now     現在日時
     * @param rsvpMap イベントIDとユーザーIDをキーにした RSVP マップ（N+1 防止用）
     * @return 送信対象ならその宛先、対象外なら {@code null}
     */
    private AlertTarget processAbsentAlertCheck(EventRsvpResponseEntity rsvp,
                                          LocalDateTime now,
                                          Map<String, EventRsvpResponseEntity> rsvpMap) {
        Long userId = rsvp.getUserId();
        Long eventId = rsvp.getEventId();

        if (!careLinkService.isUnderCare(userId)) return null;

        if (eventCheckinRepository.existsByEventIdAndUserId(eventId, userId)) return null;

        // Phase8 §15: 事前欠席連絡済みは無断不着アラート対象外
        if (rsvp.getAdvanceAbsenceReason() != null) return null;

        CareCategory category = resolveCategory(userId);
        int alertMinutes = ABSENT_ALERT_MINUTES.getOrDefault(category, MIN_ABSENT_ALERT_MINUTES);

        // Phase8 §15: 遅刻申告がある場合はカットオフを遅刻分だけ後ろにずらす
        int lateOffset = resolveLateOffset(rsvp);
        int effectiveMinutes = alertMinutes + lateOffset;
        LocalDateTime requiredCutoff = now.minusMinutes(effectiveMinutes);

        if (!isEventStartedBefore(eventId, requiredCutoff, now)) return null;

        if (lateOffset > 0) {
            log.debug("ABSENT_ALERT（遅刻オフセット適用）: eventId={}, userId={}, base={}分, offset={}分, effective={}分",
                    eventId, userId, alertMinutes, lateOffset, effectiveMinutes);
        }

        return new AlertTarget(eventId, userId);
    }

    /** 送信対象（イベントIDとケア対象者のユーザーID）。 */
    private record AlertTarget(Long eventId, Long userId) {
    }

    /**
     * 送信対象をイベントごとに {@link EventCareNotificationTriggerEvent} として publish する。
     * 配送リスナーはバッチTXのコミット後（{@code AFTER_COMMIT}）に動く。
     */
    private void publishTriggers(EventCareNotificationTriggerEvent.Kind kind, Map<Long, List<Long>> targetsByEvent) {
        targetsByEvent.forEach((eventId, userIds) ->
                eventPublisher.publishEvent(new EventCareNotificationTriggerEvent(eventId, kind, List.copyOf(userIds))));
    }

    /**
     * RSVP から遅刻オフセット分数を取得する。
     * expectedArrivalMinutesLate が設定されていれば その値、なければ 0 を返す。
     *
     * @param rsvp RSVP回答エンティティ
     * @return 遅刻オフセット分数（0以上）
     */
    private int resolveLateOffset(EventRsvpResponseEntity rsvp) {
        Integer late = rsvp.getExpectedArrivalMinutesLate();
        return (late != null) ? late : 0;
    }

    /**
     * RSVP リストを「eventId:userId」の複合キーで Map 化する（N+1 防止用）。
     *
     * @param rsvps RSVP リスト
     * @return 複合キー → RSVP のマップ
     */
    private Map<String, EventRsvpResponseEntity> buildRsvpMap(List<EventRsvpResponseEntity> rsvps) {
        return rsvps.stream()
                .collect(Collectors.toMap(
                        r -> r.getEventId() + ":" + r.getUserId(),
                        Function.identity(),
                        (a, b) -> a   // 重複時は最初のものを使用
                ));
    }

    /**
     * 指定イベントが cutoff より前に開始し、かつ現在も進行中かどうかを判定する。
     *
     * <p>カテゴリ固有のタイミングで再フィルタするために使用する。
     * DB アクセスを避けるため、{@link EventRepository#findActiveEventIdsStartedBefore} を
     * cutoff を変えて再呼び出しする。</p>
     *
     * @param eventId  対象イベントID
     * @param cutoff   開始時刻の上限（これより前に開始していること）
     * @param now      現在日時
     * @return 条件を満たす場合 true
     */
    private boolean isEventStartedBefore(Long eventId, LocalDateTime cutoff, LocalDateTime now) {
        List<Long> ids = eventRepository.findActiveEventIdsStartedBefore(now, cutoff);
        return ids.contains(eventId);
    }

    /**
     * ユーザーのケアカテゴリを解決する。
     *
     * <p>CareLinkService のキャッシュ経由で ACTIVE なケアリンクを取得し、
     * 最初のリンクのカテゴリを返す。取得できない場合は GENERAL_FAMILY を返す。</p>
     *
     * @param userId ユーザーID
     * @return ケアカテゴリ
     */
    private CareCategory resolveCategory(Long userId) {
        return careLinkService.getActiveLinksForCareRecipient(userId).stream()
                .findFirst()
                .map(link -> link.getCareCategory())
                .orElse(CareCategory.GENERAL_FAMILY);
    }
}
