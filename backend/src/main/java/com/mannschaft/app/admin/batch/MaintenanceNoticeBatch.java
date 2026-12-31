package com.mannschaft.app.admin.batch;

import com.mannschaft.app.admin.service.MaintenanceScheduleService;
import com.mannschaft.app.admin.service.MaintenanceScheduleService.DueNotice;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.fanout.NotificationFanoutJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * メンテナンスの事前通知を1分周期で拾い、fan-out ジョブに登録する（CMP-261224-2207 第4陣）。
 *
 * <p>ここで行うのはジョブの登録だけで、配信は fan-out の Worker が担う。予定の登録・変更・自動遷移とは
 * 別の取引で1件ずつ登録し、失敗した回は次の周期でやり直す。冪等キーは「予定 ID・回・開始日時」
 * （登録時の回は「予定 ID・回」）から決めるため、同じ回は二重に登録されない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaintenanceNoticeBatch {

    /** 通知種別。運営からの通知と同じ扱い（利用者が種別の設定で配信を切れる）。 */
    public static final String NOTIFICATION_TYPE = "SYSTEM_NOTICE";

    /** fan-out ジョブと通知行の {@code source_type}。{@code source_id} は予定の ID。 */
    public static final String SOURCE_TYPE = "MAINTENANCE_SCHEDULE";

    /** 全利用者宛ての受信者ソース（auth ドメインの {@code AllUsersFanoutRecipientSource}）のキーと参照。 */
    private static final String SCOPE_TYPE = "ALL_USERS";
    private static final String SCOPE_REF = "ALL";

    private final MaintenanceScheduleService scheduleService;
    private final NotificationFanoutJobService fanoutJobService;

    /** 予定の日時は JST の壁時計で保持されるため、壁時計で比べる。「いま」はここからだけ得る。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 前の回までに失敗し、まだ登録できていない回の冪等キー。毎分の失敗を毎回通知しないために覚える。
     * このサーバーのメモリだけに持つので、再起動やほかのサーバーへの交代の後は、同じ失敗をもう一度通知する。
     */
    private final Set<UUID> failingKeys = ConcurrentHashMap.newKeySet();

    /**
     * 送るべき回を登録し、新しく登録した件数を返す。分散ロックで動かなかった回は null になる。
     *
     * <p>1件が失敗しても残りを処理する。新しく失敗し始めた回があれば、全件を処理した後に例外を投げ、
     * バッチの失敗として履歴と運営者への通知に載せる。失敗し続けている間はログだけに残す。</p>
     *
     * @throws IllegalStateException 新しく失敗し始めた回がある
     */
    @BatchEndpoint(name = "maintenance-notice", description = "メンテナンス予定の事前通知を毎分登録する")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると利用者に予告なくサービス全体の停止や閲覧のみへの切替が行われる")
    @Scheduled(fixedDelay = 60_000)
    @SchedulerLock(name = "maintenanceNoticeBatch", lockAtLeastFor = "PT30S", lockAtMostFor = "PT2M")
    public Integer runBatch() {
        Map<UUID, DueNotice> due = scheduleService.findDueNotices(LocalDateTime.now(wallClock)).stream()
                .collect(Collectors.toMap(DueNotice::idempotencyKey, notice -> notice,
                        (first, second) -> first, LinkedHashMap::new));
        failingKeys.retainAll(due.keySet());

        int registered = 0;
        Map<UUID, RuntimeException> newFailures = new LinkedHashMap<>();
        for (Map.Entry<UUID, DueNotice> entry : due.entrySet()) {
            UUID key = entry.getKey();
            DueNotice notice = entry.getValue();
            try {
                if (register(notice)) {
                    registered++;
                }
                failingKeys.remove(key);
            } catch (RuntimeException e) {
                log.error("メンテナンス事前通知の登録に失敗。次の回にやり直す: scheduleId={}, round={}",
                        notice.scheduleId(), notice.round(), e);
                if (failingKeys.add(key)) {
                    newFailures.put(key, e);
                }
            }
        }
        if (!newFailures.isEmpty()) {
            throw failureOf(newFailures.keySet().stream().map(key -> due.get(key).scheduleId()).distinct().toList(),
                    newFailures);
        }
        return registered;
    }

    /** 未登録の回だけを登録する。回の時刻から許される遅れの間は毎分拾うので、登録済みは先に除く。 */
    private boolean register(DueNotice notice) {
        UUID key = notice.idempotencyKey();
        if (fanoutJobService.isEnqueued(SCOPE_TYPE, SCOPE_REF, NOTIFICATION_TYPE, key)) {
            return false;
        }
        fanoutJobService.enqueue(SCOPE_TYPE, SCOPE_REF, NOTIFICATION_TYPE, key, null,
                notice.round().messageKind(notice.mode()), new String[] {notice.title()},
                NotificationPriority.NORMAL, SOURCE_TYPE, notice.scheduleId(), null, null);
        return true;
    }

    private static IllegalStateException failureOf(List<Long> scheduleIds, Map<UUID, RuntimeException> failures) {
        Iterator<RuntimeException> causes = failures.values().iterator();
        IllegalStateException failure = new IllegalStateException(
                "メンテナンス事前通知の登録に失敗しました。次の回にやり直します: scheduleIds=" + scheduleIds, causes.next());
        causes.forEachRemaining(failure::addSuppressed);
        return failure;
    }
}
