package com.mannschaft.app.shift.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.PurgeSummary;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.RestoreSummary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;

/**
 * 既存の重なり割当の一回きり削除（CMP-261125-2115）の<b>起動の入口</b>。管理画面（システム管理者）から名前で起動する。
 *
 * <h2>入口に「管理用の一回きりバッチ」を選んだ理由</h2>
 * <ul>
 *   <li><b>起動時 Runner を採らない</b>: アプリの起動（ローリングデプロイの各 Pod・再起動・スケールアウト）の
 *       たびに走ってしまい、「本番で意図せず何度も走らない」を満たせない。事前集計を見てから実行する、という
 *       Runbook の順序も守れない</li>
 *   <li><b>{@code @Scheduled} を付けない</b>: 一過性の移行で、定期実行にすると空振りし続けるジョブが恒久的に残る
 *       （前例 {@code UserBirthYearBackfillBatchService} と同じ判断）</li>
 *   <li><b>{@link BatchEndpoint} で名前を付ける</b>: {@code POST /api/v1/system-admin/batch/{name}/trigger}
 *       （SYSTEM_ADMIN のみ）から人が明示的に起動し、結果は {@code batch_job_logs} に残る</li>
 *   <li><b>{@link SchedulerLock}</b>: 同時に 2 回押されても、ShedLock で 1 つしか走らない
 *       （管理画面は起動前に {@code ShedLockProbe} で 409 を返す）。ロックが外れた後に再度押されても、
 *       記録表の {@code UNIQUE(slot_id, user_id)} により処理は冪等</li>
 * </ul>
 *
 * <p>実行日の基準は JST（{@link UserZoneLocalDateTimeParser#SERVER_ZONE}）。「未来日」は
 * {@code slot_date >= 実行日（JST）}（マスター裁定 R3）。</p>
 *
 * <p>手順は {@code docs/operations/shift_overlap_assignment_purge.md}。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftOverlapAssignmentPurgeBatchService {

    /** 削除の ShedLock 名（{@code shedlock} 表の主キー。全バッチで一意）。 */
    static final String PURGE_LOCK_NAME = "shift_overlap_assignment_purge_once";

    /** 復元の ShedLock 名。 */
    static final String RESTORE_LOCK_NAME = "shift_overlap_assignment_restore_once";

    private final ShiftOverlapAssignmentPurgeService purgeService;
    private final Clock clock;

    /**
     * 重なり割当を削除する（R3 の対象外は記録だけ）。冪等。
     *
     * <p>{@code lockAtMostFor} の根拠: 対象は重なりのあるシフト表だけで、1 シフト表あたり親ロック 1 回・
     * 枠の読み 1 回と、外す組ごとに数本の UPDATE と後始末（予算消化・ToDo の取消）で済む。本番の事前集計
     * （Runbook）が数百組規模でも数分で終わる見積もりに対し、余裕を持って 1 時間とする。</p>
     *
     * <p><b>部分失敗</b>: シフト表ごとの失敗・後始末の取消の失敗は、処理できるものを全部処理した後で
     * {@link IllegalStateException} にする。{@code BatchExecutionAspect} がこれを捕まえて {@code batch_job_logs} を
     * FAILED にし、エラーメッセージ（失敗したシフト表の ID・後始末が未了の組の数）を残す。成功した分はコミット済みで、
     * 再実行すれば失敗した分だけをやり直す（冪等）。戻り値を void にしているのは、ShedLock が primitive を返す
     * メソッドをロックできないため（件数はログと例外メッセージに残す）。</p>
     */
    @BatchEndpoint(name = "shift-overlap-assignment-purge-once",
            description = "同じシフト表の中で、同じメンバーが時間の重なる枠に入っている割当を一回だけ片付けます。"
                    + "今日以降の枠（アーカイブ済みのシフト表を除く）は割当を外し、過去の枠とアーカイブ済みのシフト表は記録だけ残します。"
                    + "何度実行しても二重には処理されず、一部が失敗した分は失敗として残ります")
    @SchedulerLock(name = PURGE_LOCK_NAME, lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void purge() {
        LocalDate today = todayInJst();
        PurgeSummary summary = purgeService.purge(today);
        log.info("[ShiftOverlapPurge] バッチ完了: 実行日(JST)={}, 外した組={}, 記録のみ={}, 失敗したシフト表={}, "
                        + "後始末を終えた組={}, 後始末が未了の組={}",
                today, summary.purgedPairs(), summary.recordedOnlyPairs(), summary.failedScheduleIds(),
                summary.aftermathCompleted(), summary.aftermathFailedPairs());
        if (summary.hasFailures()) {
            throw new IllegalStateException(String.format(
                    "重なり割当の削除で部分失敗（再実行で失敗分だけやり直す）: 実行日(JST)=%s, 外した組=%d, 記録のみ=%d, "
                            + "失敗したシフト表=%d件 %s, 後始末が未了の組=%d",
                    today, summary.purgedPairs(), summary.recordedOnlyPairs(), summary.failedScheduleIds().size(),
                    summary.failedScheduleIds(), summary.aftermathFailedPairs()));
        }
    }

    /**
     * 外した割当を「いまの JSON に無ければ足す（重なるなら足さない）」形で戻す。冪等。
     *
     * <p>{@code lockAtMostFor} の根拠: 削除と同じ規模（記録表の PURGED 行の数）で、1 行あたりの処理は削除より軽い。</p>
     *
     * <p><b>操作者</b>: 戻した割当の履歴（{@code shift_assignments.assigned_by}、NOT NULL）には、起動した操作者
     * （SYSTEM_ADMIN）を入れる。本人を入れると「本人が自分で入った」と読めて履歴を偽る。管理画面の非同期起動
     * （{@code sync=false}）は {@code job-pool} のスレッドで認証情報を引き継がないため操作者が取れない。その場合は
     * 何も変えずに失敗にする（{@code sync=true} で起動し直す。Runbook）。ARCHIVED のシフト表・過去日の枠には戻さない。</p>
     */
    @BatchEndpoint(name = "shift-overlap-assignment-restore-once",
            description = "重なり割当の削除を元に戻します。いまの割当にいないメンバーだけを足し、時間が重なる場合・定員に達している場合・"
                    + "アーカイブ済み・過去の枠の場合は足しません。予算の消化・ToDo・依頼は元に戻りません。"
                    + "『同期実行』で実行してください（非同期の『実行』では操作者を記録できず失敗します）")
    @SchedulerLock(name = RESTORE_LOCK_NAME, lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void restore() {
        Long operatorUserId = SecurityUtils.getCurrentUserIdOrNull();
        if (operatorUserId == null) {
            throw new IllegalStateException("復元の操作者が取れないため何もしません。管理画面から sync=true で起動してください"
                    + "（戻した割当の履歴に操作者を残すため）");
        }
        LocalDate today = todayInJst();
        RestoreSummary summary = purgeService.restore(operatorUserId, today);
        log.info("[ShiftOverlapPurge] 復元バッチ完了: 操作者={}, 実行日(JST)={}, 復元={}, すでにいる={}, 重なり={}, 満員={}, "
                        + "ARCHIVED・過去日={}",
                operatorUserId, today, summary.restoredPairs(), summary.skippedAlreadyAssigned(),
                summary.skippedOverlap(), summary.skippedCapacity(), summary.skippedNotRestorable());
    }

    /** 実行日（JST）。「未来日」は {@code slot_date >= 実行日}（R3）。 */
    private LocalDate todayInJst() {
        return LocalDate.now(clock.withZone(UserZoneLocalDateTimeParser.SERVER_ZONE));
    }
}
