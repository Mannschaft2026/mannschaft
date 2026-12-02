package com.mannschaft.app.shift.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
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
     */
    @BatchEndpoint(name = "shift-overlap-assignment-purge-once",
            description = "CMP-261125-2115 同一シフト表内で時間が重なる既存割当を一回だけ片付ける（未来日かつARCHIVED以外は外し、"
                    + "過去日・ARCHIVEDは記録のみ。冪等・再実行可。手順は docs/operations/shift_overlap_assignment_purge.md）")
    @SchedulerLock(name = PURGE_LOCK_NAME, lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void purge() {
        LocalDate today = LocalDate.now(clock.withZone(UserZoneLocalDateTimeParser.SERVER_ZONE));
        PurgeSummary summary = purgeService.purge(today);
        log.info("[ShiftOverlapPurge] バッチ完了: 実行日(JST)={}, 外した組={}, 記録のみ={}",
                today, summary.purgedPairs(), summary.recordedOnlyPairs());
    }

    /**
     * 外した割当を「いまの JSON に無ければ足す（重なるなら足さない）」形で戻す。冪等。
     *
     * <p>{@code lockAtMostFor} の根拠: 削除と同じ規模（記録表の PURGED 行の数）で、1 行あたりの処理は削除より軽い。</p>
     */
    @BatchEndpoint(name = "shift-overlap-assignment-restore-once",
            description = "CMP-261125-2115 重なり割当の削除を戻す（いまの割当に無い人だけを足す。重なる・満員なら足さない。"
                    + "予算消化・ToDo・依頼は戻さない。手順は docs/operations/shift_overlap_assignment_purge.md）")
    @SchedulerLock(name = RESTORE_LOCK_NAME, lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void restore() {
        RestoreSummary summary = purgeService.restore();
        log.info("[ShiftOverlapPurge] 復元バッチ完了: 復元={}, すでにいる={}, 重なり={}, 満員={}",
                summary.restoredPairs(), summary.skippedAlreadyAssigned(), summary.skippedOverlap(),
                summary.skippedCapacity());
    }
}
