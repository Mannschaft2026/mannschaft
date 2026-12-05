package com.mannschaft.app.shiftbudget.listener;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.event.ShiftPublishedEvent;
import com.mannschaft.app.shift.event.ShiftUnarchivedEvent;
import com.mannschaft.app.shift.repository.ShiftHourlyRateRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetFailedEventService;
import com.mannschaft.app.shiftbudget.event.ShiftBudgetHourlyRateMissingEvent;
import com.mannschaft.app.shiftbudget.service.ThresholdAlertEvaluationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * F08.7 シフト公開→消化記録 hook（Phase 9-β / 設計書 §11.1）。
 *
 * <p>{@link ShiftPublishedEvent} を {@code AFTER_COMMIT} で購読し、
 * 当該シフトの全 (slot × assigned_user_ids) 組み合わせに対して
 * {@code shift_budget_consumptions} を PLANNED で記録する。</p>
 *
 * <p><strong>方針</strong>:</p>
 * <ul>
 *   <li>フィーチャーフラグ OFF 時: early return（既存シフト機能を阻害しない）</li>
 *   <li>当月 allocation 不在時: WARN ログ + no-op（マスター御裁可 Q3、UC-2 は事前作成運用）</li>
 *   <li>個別 (slot,user) で例外発生時: 当該分のみスキップして残りは継続
 *       （hook 失敗が main トランザクションを巻き戻さないよう
 *        {@link com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService#recordSingleConsumption}
 *        が {@code REQUIRES_NEW} で動く）</li>
 *   <li>致命的エラー: ERROR ログ + 監査ログ {@code SHIFT_BUDGET_CONSUMPTION_FAILED}</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftBudgetConsumptionRecordListener {

    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetRateQueryRepository rateQueryRepository;
    private final ShiftBudgetConsumptionService consumptionService;
    private final ShiftSlotRepository slotRepository;
    private final ShiftHourlyRateRepository hourlyRateRepository;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    /** Phase 9-δ で追加: 閾値判定 hook */
    private final ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    /** Phase 10-β で追加: 失敗イベントの永続化（リトライバッチ + 管理 API の入口） */
    private final ShiftBudgetFailedEventService failedEventService;
    /**
     * CMP-260910-1555 で追加: 時給未設定により消化記録をスキップしたことの管理者通知。
     *
     * <p>ここでは {@link ShiftBudgetHourlyRateMissingEvent} を publish するだけで、実配送は
     * {@code ShiftBudgetHourlyRateMissingNotificationListener} が AFTER_COMMIT 境界の後に行う
     * （CMP-056 / Issue #2990 の正規形。配送 Runner を業務側から直接呼ばない）。</p>
     */
    private final ApplicationEventPublisher eventPublisher;

    /**
     * CMP-261203-1211 PR-2: アーカイブ解除（ARCHIVED → PUBLISHED）で、公開時と同じ計上をやり直す。
     *
     * <p>アーカイブで取り消された消化（{@code ShiftBudgetConsumptionCancelListener}）を、解除で進めた新しい公開世代で
     * 計上し直す。計上の本体は公開時と同じ {@link #onShiftPublished}（同じ解決・同じ時給の扱い・同じ失敗の記録）で、
     * 解除のイベントから同じ 4 つの値（シフト表・チーム・操作者・公開世代）を渡して呼ぶ。本体を別メソッドへ切り出さないのは、
     * 本体が持つ他ドメイン参照の凍結済み違反（D-1・D-5）が、メソッド名を含む記述で凍結ストアに載っており、切り出すと
     * 同じ違反が新規として検出されるため（凍結ストアへは行を足さない）。</p>
     *
     * <p>二重計上にならないのは、{@code recordSingleConsumption} が「同じ (slot, user) に同じ世代の PLANNED があれば
     * 記録しない」冪等で、親行ロックの下で現在の公開世代・PUBLISHED かを確かめるため（イベントが重複しても、解除の後に
     * 再アーカイブされても計上しない）。{@code publishedAt} は本体が使わない（通知の冪等キー用）ので null を渡す。
     * 本メソッドは {@code ShiftPublishedEvent} を発行しない（公開通知は出さない）。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "殿の裁定: 記録と取消は対であり、片方だけ止まれば予算残高が壊れる。対になっているものを別々に扱ってはならず、いずれも常時実行とする")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onShiftUnarchived(ShiftUnarchivedEvent event) {
        onShiftPublished(new ShiftPublishedEvent(event.getScheduleId(), event.getTeamId(),
                event.getUnarchivedByUserId(), null, event.getPublicationGeneration()));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "殿の裁定: 記録と取消は対であり、片方だけ止まれば予算残高が壊れる。対になっているものを別々に扱ってはならず、いずれも常時実行とする")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onShiftPublished(ShiftPublishedEvent event) {
        Long scheduleId = event.getScheduleId();
        Long teamId = event.getTeamId();

        // 計上先の組織（F01.2.1 §9.2 #14）。チームは複数の組織に加盟しうるため、チームから組織を
        // 推測せず、スロットごとに「そのチーム・日付に予算割当を持つ組織」を割当から解決する。
        // 監査ログ・時給未設定の通知・失敗イベントは、計上した組織ごとに分けて出す
        // （組織 Y の利用者の情報を組織 X の予算管理者へ流さない）。
        Map<Long, OrgTally> tallies = new java.util.LinkedHashMap<>();
        try {
            Map<Long, Boolean> featureEnabledByOrg = new java.util.HashMap<>();

            // 計上先の組織が確定できなかったスロット数（組織に帰属させられないので組織なしで監査する）
            int unresolvedSkipped = 0;

            List<ShiftSlotEntity> slots =
                    slotRepository.findByScheduleIdOrderBySlotDateAscStartTimeAsc(scheduleId);

            // 割当解決を再利用し、旧世代だけに残る組織もフラグ判定へ含める。
            Map<ShiftSlotEntity, Optional<ShiftBudgetAllocationEntity>> allocationsBySlot = new java.util.IdentityHashMap<>();
            for (ShiftSlotEntity slot : slots) {
                Optional<ShiftBudgetAllocationEntity> allocation = resolveAllocationForSlot(teamId, slot);
                allocationsBySlot.put(slot, allocation);
                allocation.ifPresent(a -> featureEnabledByOrg.computeIfAbsent(
                        a.getOrganizationId(), featureService::isEnabled));
            }
            for (Long organizationId : consumptionService.findOlderPlannedOrganizationIds(
                    scheduleId, event.getPublicationGeneration())) {
                featureEnabledByOrg.computeIfAbsent(organizationId, featureService::isEnabled);
            }
            if (!featureEnabledByOrg.isEmpty() && featureEnabledByOrg.values().stream().noneMatch(Boolean::booleanValue)) {
                return;
            }
            for (var entry : featureEnabledByOrg.entrySet()) {
                if (entry.getValue()) {
                    tallies.put(entry.getKey(), new OrgTally());
                }
            }
            var cleanup = consumptionService.cancelOldPlannedForPublication(
                    scheduleId, event.getPublicationGeneration(), Set.copyOf(tallies.keySet()));
            if (!cleanup.accepted()) {
                return;
            }
            for (var entry : cleanup.cancellation().countsByOrganization().entrySet()) {
                try {
                    auditLogService.record("SHIFT_BUDGET_CONSUMPTION_CANCELLED",
                            event.getTriggeredByUserId(), null, teamId, entry.getKey(), null, null, null,
                            String.format("{\"shift_schedule_id\":%d,\"cancelled_count\":%d,\"source\":\"RE_PUBLISHED\"}",
                                    scheduleId, entry.getValue()));
                } catch (Exception auditEx) {
                    // 取消はcommit済み。監査のenqueue拒否で新しい計上まで止めない。
                    log.error("F08.7 hook: 再公開取消の監査投入失敗（記録処理は継続）: "
                                    + "scheduleId={}, organizationId={}", scheduleId, entry.getKey(), auditEx);
                }
            }
            for (var entry : cleanup.cancellation().organizationsByAllocation().entrySet()) {
                try {
                    thresholdAlertEvaluationService.evaluateAndTrigger(entry.getKey());
                } catch (Exception thresholdEx) {
                    recordFailureSafe(entry.getValue(), ShiftBudgetFailedEventType.THRESHOLD_ALERT,
                            entry.getKey(), Map.of("allocation_id", entry.getKey(),
                                    "shift_schedule_id", scheduleId, "operation", "RE_PUBLISHED"),
                            thresholdEx);
                }
            }

            for (ShiftSlotEntity slot : slots) {
                // 当日の allocation を解決（割当を持つ組織 → その組織の allocation）
                Optional<ShiftBudgetAllocationEntity> allocOpt = allocationsBySlot.get(slot);
                if (allocOpt.isEmpty()) {
                    log.warn("F08.7 hook: 該当 allocation 不在または計上先の組織を一意に決められない"
                                    + "（事前作成漏れの可能性）: teamId={}, slotDate={}, slotId={}",
                            teamId, slot.getSlotDate(), slot.getId());
                    unresolvedSkipped++;
                    continue;
                }
                ShiftBudgetAllocationEntity allocation = allocOpt.get();
                Long organizationId = allocation.getOrganizationId();

                // フィーチャーフラグ判定（計上先の組織で判定。OFF なら何もせず既存シフト機能を阻害しない）
                if (!featureEnabledByOrg.computeIfAbsent(organizationId, featureService::isEnabled)) {
                    log.debug("F08.7 hook: フィーチャーフラグ OFF のためスキップ: organizationId={}",
                            organizationId);
                    continue;
                }
                OrgTally tally = tallies.computeIfAbsent(organizationId, k -> new OrgTally());

                List<Long> assignedUserIds = parseAssignedUserIds(slot.getAssignedUserIds());
                if (assignedUserIds.isEmpty()) {
                    continue;  // 未割当スロットは消化記録しない
                }

                BigDecimal hours = ShiftBudgetConsumptionService.calculateHours(
                        slot.getStartTime(), slot.getEndTime());

                // CMP-261115-1821: 枠の値は一度だけ読む（他ドメイン Entity への参照箇所を増やさない。D-1 凍結）
                Long slotId = slot.getId();
                java.time.LocalDate slotDate = slot.getSlotDate();
                for (Long userId : assignedUserIds) {
                    // CMP-261115-1821: 個別失敗の failed_event に実計上入力を残すため、採った時給を外で保持する
                    BigDecimal adoptedRate = null;
                    try {
                        // CMP-260910-1555: 是正前はここで .orElse(BigDecimal.ZERO) としており、
                        // 時給未登録のメンバーを「単価 0 円で記録成功」として扱っていた。
                        // 消化額は 0 のまま増えず、消化率も 0% なので 80/100/120% の閾値警告も
                        // 永久に発火せず、ログは recorded=N, skipped=0 と成功を報告する——
                        // すなわち予算管理が丸ごと無効なのに誰にも分からない状態を作っていた。
                        // 0 円という誤った金額を台帳に残すより記録しないほうが正しいので skip し、
                        // 対象ユーザーを集めて hook の最後に予算管理者へ通知する（黙らせない）。
                        Optional<BigDecimal> hourlyRateOpt = hourlyRateRepository
                                .findEffectiveRate(userId, teamId, slotDate)
                                .map(r -> r.getHourlyRate());
                        // CMP-261115-1821: 存在する 0・負数も未設定と同じく計上しない（0 円・負額で台帳を汚さない）。
                        // 公開時の検証後に時給が削除・訂正された場合もここで止まる。黙らせず、既存の通知集合に
                        // 含めたうえで、組織が解決済みなので当該組織の failed_event にも理由を残す（0 へ置換しない）。
                        String rateProblem = hourlyRateOpt.isEmpty() ? RATE_MISSING
                                : (hourlyRateOpt.get().signum() <= 0 ? RATE_NON_POSITIVE : null);
                        if (rateProblem != null) {
                            log.warn("F08.7 hook: 時給が未設定または正数でないため消化記録をスキップ: "
                                            + "teamId={}, userId={}, slotId={}, slotDate={}, reason={}",
                                    teamId, userId, slotId, slotDate, rateProblem);
                            tally.missingRateUserIds.add(userId);
                            tally.skipped++;
                            recordFailureSafe(organizationId, ShiftBudgetFailedEventType.CONSUMPTION_RECORD,
                                    scheduleId,
                                    consumptionFailurePayload(scheduleId, teamId, slotId, slotDate, userId, rateProblem,
                                            allocation.getId(), organizationId, event.getPublicationGeneration(), null, null),
                                    "hourly rate " + rateProblem + ": slot=" + slotId + ", user=" + userId);
                            continue;
                        }
                        BigDecimal hourlyRate = hourlyRateOpt.get();
                        adoptedRate = hourlyRate;

                        boolean recorded = consumptionService.recordSingleConsumption(
                                allocation.getId(),
                                scheduleId,
                                slotId,
                                userId,
                                hourlyRate,
                                hours,
                                event.getPublicationGeneration());
                        if (!recorded) {
                            continue;
                        }
                        tally.recorded++;

                        // Phase 9-δ 追加: 各 (slot,user) PLANNED INSERT 後に閾値判定を呼ぶ。
                        // 例外は飲み込む（既存パターン踏襲: hook 失敗が main トランザクションを巻き戻さないため）
                        try {
                            thresholdAlertEvaluationService.evaluateAndTrigger(allocation.getId());
                        } catch (Exception thresholdEx) {
                            log.error("F08.7 hook: 閾値判定失敗（処理継続）: allocId={}, slot={}, user={}",
                                    allocation.getId(), slotId, userId, thresholdEx);
                            // Phase 10-β: 失敗イベントとして永続化 → リトライバッチ + 管理 API で根治
                            recordFailureSafe(organizationId,
                                    ShiftBudgetFailedEventType.THRESHOLD_ALERT,
                                    allocation.getId(),
                                    Map.of(
                                            "allocation_id", allocation.getId(),
                                            "shift_schedule_id", scheduleId,
                                            "slot_id", slotId,
                                            "user_id", userId
                                    ),
                                    thresholdEx);
                        }
                    } catch (IllegalStateException e) {
                        // CONFIRMED 既存 → スキップして他継続（個別エラーで全体を止めない）
                        log.warn("F08.7 hook: CONFIRMED 既存のため skip: slot={}, user={}, msg={}",
                                slotId, userId, e.getMessage());
                        tally.skipped++;
                    } catch (Exception e) {
                        log.error("F08.7 hook: 個別消化記録失敗 (skip): slot={}, user={}",
                                slotId, userId, e);
                        tally.skipped++;
                        // CMP-261115-1821: 個別失敗もログだけで終わらせず、当該組織の failed_event に残す。
                        // 全体 catch へ投げると他の (slot,user) まで止まるため、ここで個別に記録して残りを続ける。
                        recordFailureSafe(organizationId, ShiftBudgetFailedEventType.CONSUMPTION_RECORD,
                                scheduleId,
                                consumptionFailurePayload(scheduleId, teamId, slotId, slotDate, userId, REASON_RECORD_FAILED,
                                        allocation.getId(), organizationId, event.getPublicationGeneration(), adoptedRate, hours),
                                e);
                    }
                }
            }

            if (tallies.isEmpty() && unresolvedSkipped == 0) {
                // 計上先の組織が 1 つも確定せず、スキップもしていない（全スロットがフラグ OFF の組織、
                // またはスロット無し）。既存シフト機能を阻害しないよう何も記録せず終える。
                return;
            }

            if (unresolvedSkipped > 0) {
                log.warn("F08.7 hook: 計上先を決められないスロットあり: scheduleId={}, teamId={}, skipped={}",
                        scheduleId, teamId, unresolvedSkipped);
                auditLogService.record(
                        "SHIFT_BUDGET_CONSUMPTION_RECORDED",
                        event.getTriggeredByUserId(), null,
                        teamId, null,
                        null, null, null,
                        String.format("{\"shift_schedule_id\":%d,\"recorded_count\":0,\"skipped_count\":%d,"
                                        + "\"missing_hourly_rate_count\":0}",
                                scheduleId, unresolvedSkipped));
            }

            for (Map.Entry<Long, OrgTally> entry : tallies.entrySet()) {
                Long organizationId = entry.getKey();
                OrgTally tally = entry.getValue();
                if (tally.recorded == 0 && tally.skipped == 0) {
                    continue;
                }
                log.info("F08.7 hook: シフト公開→消化記録完了: scheduleId={}, organizationId={}, recorded={}, "
                                + "skipped={}, missingHourlyRateUsers={}",
                        scheduleId, organizationId, tally.recorded, tally.skipped,
                        tally.missingRateUserIds.size());

                auditLogService.record(
                        "SHIFT_BUDGET_CONSUMPTION_RECORDED",
                        event.getTriggeredByUserId(), null,
                        teamId, organizationId,
                        null, null, null,
                        String.format("{\"shift_schedule_id\":%d,\"recorded_count\":%d,\"skipped_count\":%d,"
                                        + "\"missing_hourly_rate_count\":%d}",
                                scheduleId, tally.recorded, tally.skipped, tally.missingRateUserIds.size()));

                // CMP-260910-1555: 時給未設定は「黙って 0 円」ではなく、その予算を持つ組織の管理者へ届ける。
                // publish の失敗が消化記録の成功を無かったことにしてはならないので、ここでも個別に握る
                // （配送側は失敗した受信者を NOTIFICATION_SEND の failed event に残して再送経路へ載せる）。
                if (!tally.missingRateUserIds.isEmpty()) {
                    try {
                        eventPublisher.publishEvent(new ShiftBudgetHourlyRateMissingEvent(
                                organizationId, teamId,
                                rateQueryRepository.findTeamSlugByTeamId(teamId).orElse(null),
                                scheduleId, List.copyOf(tally.missingRateUserIds)));
                    } catch (Exception notifyEx) {
                        log.error("F08.7 hook: 時給未設定警告イベントの publish に失敗（消化記録自体は完了済）: "
                                        + "scheduleId={}, teamId={}, organizationId={}, missingUsers={}",
                                scheduleId, teamId, organizationId, tally.missingRateUserIds.size(), notifyEx);
                    }
                }
            }

        } catch (Exception e) {
            // hook 全体の致命的失敗を握りつぶす（main トランザクション保護）。
            // ただし監査ログ + ERROR ログ + Phase 10-β failed_events でフォレンジック可能性を残す。
            log.error("F08.7 hook: シフト公開消化記録の致命的失敗: scheduleId={}, teamId={}",
                    scheduleId, teamId, e);
            try {
                auditLogService.record(
                        "SHIFT_BUDGET_CONSUMPTION_FAILED",
                        event.getTriggeredByUserId(), null,
                        teamId, null,
                        null, null, null,
                        String.format("{\"shift_schedule_id\":%d,\"error\":\"%s\"}",
                                scheduleId, escapeJson(e.getMessage())));
            } catch (Exception ignore) {
                // 監査ログ書き込みも失敗した場合は諦める（メイン処理は既に完了済み）
            }
            // Phase 10-β: 計上先の組織が確定していれば failed_events にも記録。
            // 確定前（hook 入口で例外）は組織が無いため記録不可（チームから組織を推測して記録しない）。
            try {
                for (Long failedOrgId : tallies.keySet()) {
                    recordFailureSafe(failedOrgId,
                            ShiftBudgetFailedEventType.CONSUMPTION_RECORD,
                            scheduleId,
                            Map.of(
                                    "shift_schedule_id", scheduleId,
                                    "team_id", teamId,
                                    "publication_generation", event.getPublicationGeneration(),
                                    "triggered_by_user_id",
                                    event.getTriggeredByUserId() == null ? -1L : event.getTriggeredByUserId()
                            ),
                            e);
                }
            } catch (Exception ignore) {
                // failed_events 記録自体の失敗も諦める（ERROR ログは既に出ている）
            }
        }
    }

    /** 組織ごとの計上集計（監査ログ・通知を組織単位で出すため）。 */
    private static final class OrgTally {
        private int recorded;
        private int skipped;
        /** 時給未設定でスキップしたユーザー（重複なし・昇順）。 */
        private final Set<Long> missingRateUserIds = new TreeSet<>();
    }

    /** CMP-261115-1821: 個別計上失敗の payload の版。 */
    static final int CONSUMPTION_FAILURE_PAYLOAD_SCHEMA_VERSION = 1;
    /** 時給行が無い。 */
    static final String RATE_MISSING = "MISSING";
    /** 時給が 0 以下（または null）。 */
    static final String RATE_NON_POSITIVE = "NON_POSITIVE";
    /** 正数の時給を採った後の記録処理（INSERT・予算加算など）が失敗した。 */
    static final String REASON_RECORD_FAILED = "RECORD_FAILED";

    /**
     * CMP-261115-1821: 個別 (slot,user) の計上失敗を当該組織の failed_event に残す payload。
     *
     * <p>欠測値を 0 へ置換しない（時給・時間が無いときは項目自体を入れない）。他組織の金銭情報は混ぜない
     * （呼び出し側は計上先の組織の failed_event にだけ記録する）。</p>
     */
    private static Map<String, Object> consumptionFailurePayload(Long scheduleId, Long teamId, Long slotId,
                                                                 java.time.LocalDate slotDate, Long userId, String reason, Long allocationId,
                                                                 Long organizationId, long publicationGeneration,
                                                                 BigDecimal hourlyRate, BigDecimal hours) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("schema_version", CONSUMPTION_FAILURE_PAYLOAD_SCHEMA_VERSION);
        payload.put("shift_schedule_id", scheduleId);
        payload.put("team_id", teamId);
        payload.put("slot_id", slotId);
        payload.put("user_id", userId);
        payload.put("slot_date", String.valueOf(slotDate));
        payload.put("reason", reason);
        payload.put("allocation_id", allocationId);
        payload.put("organization_id", organizationId);
        payload.put("publication_generation", publicationGeneration);
        if (hourlyRate != null) {
            payload.put("hourly_rate", hourlyRate.toPlainString());
        }
        if (hourlyRate != null && hours != null) {
            payload.put("hours", hours.toPlainString());
        }
        return payload;
    }

    /**
     * Phase 10-β: 失敗イベント記録を例外安全に呼ぶ。
     * recordFailure 自体が例外を投げても hook の他処理に影響しないよう catch する。
     */
    private void recordFailureSafe(Long organizationId, ShiftBudgetFailedEventType eventType,
                                   Long sourceId, Map<String, Object> payload, Throwable cause) {
        recordFailureSafe(organizationId, eventType, sourceId, payload,
                cause.getClass().getSimpleName() + ": " + cause.getMessage());
    }

    /** 例外を伴わない失敗（時給の欠測など）を例外安全に記録する。 */
    private void recordFailureSafe(Long organizationId, ShiftBudgetFailedEventType eventType,
                                   Long sourceId, Map<String, Object> payload, String errorMsg) {
        try {
            failedEventService.recordFailure(organizationId, eventType, sourceId, payload, errorMsg);
        } catch (Exception recEx) {
            log.error("F08.7 hook: failed_events 記録自体も失敗（諦め）: orgId={}, eventType={}",
                    organizationId, eventType, recEx);
        }
    }

    /**
     * スロット日付に該当する allocation を、計上先の組織から解決する（F01.2.1 §9.2 #14）。
     *
     * <ol>
     *   <li>チーム個別の割当（{@code team_id = T}）を持ち、T が ACTIVE 加盟している組織。作成時に
     *       重なる期間は 1 組織に限られるので通常 1 件。複数なら決められないのでスキップ</li>
     *   <li>無ければ、T が ACTIVE 加盟している組織のうち、組織全体割当（{@code team_id IS NULL}）を持つ組織。
     *       ちょうど 1 件のときだけ採用する。複数の親が組織全体割当を持つ場合は計上先を決められないため、
     *       任意の 1 件に計上せずスキップする</li>
     * </ol>
     */
    private Optional<ShiftBudgetAllocationEntity> resolveAllocationForSlot(Long teamId, ShiftSlotEntity slot) {
        List<Long> teamScopeOrgIds = allocationRepository
                .findOrganizationIdsWithTeamAllocationContaining(teamId, slot.getSlotDate());
        if (teamScopeOrgIds.size() > 1) {
            log.error("F08.7 hook: 同じチーム・日付に複数の組織が割当を持つ（重複禁止の破れ）。計上しない: "
                    + "teamId={}, slotDate={}, organizationIds={}", teamId, slot.getSlotDate(), teamScopeOrgIds);
            return Optional.empty();
        }
        if (teamScopeOrgIds.size() == 1) {
            return allocationRepository.findContainingPeriod(
                    teamScopeOrgIds.get(0), teamId, slot.getSlotDate());
        }
        List<Long> orgWideOrgIds = allocationRepository
                .findOrganizationIdsWithOrgWideAllocationContaining(teamId, slot.getSlotDate());
        if (orgWideOrgIds.size() == 1) {
            return allocationRepository.findContainingPeriod(orgWideOrgIds.get(0), null, slot.getSlotDate());
        }
        return Optional.empty();
    }

    /**
     * {@code shift_slots.assigned_user_ids} (JSON 文字列) を List&lt;Long&gt; にデシリアライズする。
     */
    private List<Long> parseAssignedUserIds(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Long>>() {
            });
        } catch (JsonProcessingException e) {
            log.warn("F08.7 hook: assigned_user_ids デシリアライズ失敗: json={}", json, e);
            return Collections.emptyList();
        }
    }

    private String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
