package com.mannschaft.app.reservation.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.timezone.TeamTimezoneResolver;
import com.mannschaft.app.reservation.entity.ReservationEntity;
import com.mannschaft.app.reservation.entity.ReservationReminderEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import com.mannschaft.app.reservation.event.ReservationReminderDispatchEvent;
import com.mannschaft.app.reservation.repository.ReservationRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 予約リマインド実送信バッチ（F03.4 段階拡張 ⑥ / Issue #2997 G3 で通知を業務TXから切り離し）。
 *
 * <p>予約確定時に {@link com.mannschaft.app.reservation.event.ReservationReminderEventListener} が
 * {@code reservation_reminders} へ {@code remind_at} / {@code status = PENDING} で生成したリマインダーを、
 * {@code remind_at} 到来後に拾って実際に通知送出する配線である。</p>
 *
 * <p><b>実行タイミング:</b> {@code @Scheduled(fixedDelay = 60_000)}（1 分間隔。設計書 §リマインドバッチに合致）。
 * 多重起動防止のため {@link SchedulerLock} を付ける（{@link EmergencyClosureReminderBatchService} の作法に倣う）。</p>
 *
 * <h2>トランザクション境界（是正後）</h2>
 * <p>本クラスは<b>トランザクションを持たない非 TX オーケストレータ</b>である（是正前は全体を 1 つの {@code @Transactional} で包み、
 * 通知を業務TX内で送っていたため、1 件の失敗が他のリマインダーの SENT 記録まで巻き戻していた）。
 * 1 件ごとの処理は {@link ReservationReminderDispatchRunner#publishOne}（{@code REQUIRES_NEW}・別 Bean）に委譲し、
 * そこでは配送要求の publish だけを行う。実通知は
 * {@link com.mannschaft.app.reservation.event.ReservationReminderDispatchNotificationListener} が AFTER_COMMIT で行い、
 * 送信済みの印（SENT）はそのリスナーが配送の前に先取りする。契約の詳細は {@link ReservationReminderDispatchRunner}。</p>
 *
 * <p><b>通知チャネル:</b> アプリ内通知 ＋ WebPush dispatch（チャネル非依存）。
 * 設計書 §F04.3 連携の通知タイプ {@code RESERVATION_REMINDER} を用いる。メールは設計書に無いため送らない。</p>
 *
 * <p><b>受信者・枠情報の解決:</b> {@code reservation_reminders} は {@code reservationId} のみ保持するため、
 * reservation（受信者 {@code userId}・{@code teamId}・{@code reservationSlotId}）→ slot（タイトル・開始日時）
 * の順に辿って解決する。N+1 を避けるため reservation / slot を一括取得してからループ処理する。
 * 解決できない行（予約が論理削除された等）は PENDING のままスキップする（送れないので印を立てない）。</p>
 *
 * <h2>再開時の下限（陣 A2b AC8 — {@code BackgroundFeatureMode} 第二の型の是正）</h2>
 * <p>対象抽出は「PENDING かつ {@code remind_at <= now}」という<b>未処理フラグ＋上限だけ</b>であり、
 * 停止や障害を跨いで再開すると、とうに始まった枠のリマインドまで一度に吐き出していた。
 * リマインドは「これから来る予約」の知らせなので、<b>枠開始（{@code slot_date + start_time}、チームの TZ）が
 * まだ未来のものだけを送る</b>。開始を過ぎたものは送らず、条件付き UPDATE で {@code CANCELLED} へ送って
 * 次周回で拾い直さない（{@link ReservationReminderDispatchRunner#cancelStale}）。
 * 判定は注入 {@link Clock} の瞬間で行い、ゲートが {@code ALWAYS} のままでも成り立つ（AC14）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReservationReminderDispatchBatchService {

    private final ReservationReminderService reminderService;
    private final ReservationRepository reservationRepository;
    private final ReservationSlotRepository slotRepository;
    private final ReservationReminderDispatchRunner reminderRunner;
    private final TeamTimezoneResolver timezoneResolver;
    private final Clock clock;

    /**
     * {@code remind_at} が到来した PENDING リマインダーを拾って配送要求を publish する。
     *
     * <p>1 件の失敗（項目TXのロールバック・event-pool の投入拒否等）は ERROR ログに記録して次の行へ進み、
     * その行は PENDING のまま残って次周回で再送される。</p>
     */
    @BatchEndpoint(name = "reservation-reminder-dispatch",
            description = "予約リマインド（remind_at 到来済み PENDING）を 1 分毎に通知送出する")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "閉鎖中は予約リマインドの送信が止まる。再開しても安全な根拠は陣 A2b-1 の下限是正: 送るのは枠開始が未来のリマインドだけで、開始済みの枠の PENDING は送らず CANCELLED にする")
    @Scheduled(fixedDelay = 60_000)
    @SchedulerLock(name = "reservationReminderDispatchBatch", lockAtLeastFor = "30s", lockAtMostFor = "5m")
    public void dispatchDueReminders() {
        // remind_at 到来済み PENDING の取得は Service 経由（Clock は Service が保持・直書き禁止）。
        List<ReservationReminderEntity> dueReminders = reminderService.findDueReminders();
        if (dueReminders.isEmpty()) {
            return;
        }

        // N+1 対策: reservation / slot を一括取得してからループ処理する。
        Set<Long> reservationIds = dueReminders.stream()
                .map(ReservationReminderEntity::getReservationId)
                .collect(Collectors.toSet());
        Map<Long, ReservationEntity> reservationMap = reservationRepository.findAllById(reservationIds)
                .stream()
                .collect(Collectors.toMap(ReservationEntity::getId, r -> r));
        Set<Long> slotIds = reservationMap.values().stream()
                .map(ReservationEntity::getReservationSlotId)
                .collect(Collectors.toSet());
        Map<Long, ReservationSlotEntity> slotMap = slotRepository.findAllById(slotIds)
                .stream()
                .collect(Collectors.toMap(ReservationSlotEntity::getId, s -> s));
        // 枠開始の判定に使うチーム TZ は件数によらず 1 回で引く（N+1 を作らない）。
        Map<Long, ZoneId> zones = timezoneResolver.resolveZones(reservationMap.values().stream()
                .map(ReservationEntity::getTeamId)
                .collect(Collectors.toSet()));
        Instant now = clock.instant();

        int published = 0;
        int cancelled = 0;
        for (ReservationReminderEntity reminder : dueReminders) {
            ReservationEntity reservation = reservationMap.get(reminder.getReservationId());
            if (reservation == null) {
                // 予約が論理削除された等で解決できない。送れないので PENDING のまま記録のみ。
                log.warn("予約リマインド送出スキップ: 予約が解決できません reminderId={}, reservationId={}",
                        reminder.getId(), reminder.getReservationId());
                continue;
            }
            ReservationSlotEntity slot = slotMap.get(reservation.getReservationSlotId());
            if (slot == null) {
                log.warn("予約リマインド送出スキップ: 枠が解決できません reminderId={}, reservationId={}, slotId={}",
                        reminder.getId(), reservation.getId(), reservation.getReservationSlotId());
                continue;
            }
            if (!ReservationSlotStartBoundary.startsAfter(timezoneResolver, slot.getSlotDate(), slot.getStartTime(),
                    zones.getOrDefault(reservation.getTeamId(), ReservationSlotStartBoundary.defaultZone()), now)) {
                // 枠開始を過ぎたリマインドは送る意味が無い（停止明けの吐き出し禁止）。CANCELLED へ送って拾い直さない。
                try {
                    if (reminderRunner.cancelStale(reminder.getId())) {
                        cancelled++;
                    }
                } catch (Exception e) {
                    // CANCELLED にできなかった行は PENDING のまま残り、次周回で同じ判定により再度 CANCELLED を試みる（送信はしない）。
                    log.error("開始済み枠の予約リマインドの取消に失敗（次回再試行・送信はしない）: reminderId={}, reservationId={}",
                            reminder.getId(), reservation.getId(), e);
                }
                continue;
            }
            try {
                if (reminderRunner.publishOne(new ReservationReminderDispatchEvent(
                        reminder.getId(),
                        reservation.getId(),
                        reservation.getTeamId(),
                        reservation.getUserId(),
                        slot.getSlotDate(),
                        slot.getStartTime(),
                        slot.getTitle()))) {
                    published++;
                }
            } catch (Exception e) {
                // 項目TXのロールバック・event-pool 投入拒否等。印は立っていない（PENDING のまま）ので次周回で再送される。
                // 他のリマインダーの処理には影響しない。
                log.error("予約リマインド送出失敗（次回再送）: reminderId={}, reservationId={}",
                        reminder.getId(), reservation.getId(), e);
            }
        }
        log.info("予約リマインド送出バッチ: 対象{}件中 {}件の配送要求を発行・枠開始済み {}件を CANCELLED",
                dueReminders.size(), published, cancelled);
    }
}
