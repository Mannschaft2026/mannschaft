package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import com.mannschaft.app.shiftbudget.port.ShiftBudgetPublicationPort;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * F08.7 シフト予算消化記録サービス（Phase 9-β、F03.5 hook 内ロジック。CMP-260909-2152 で期間締めに合わせて改修）。
 *
 * <p>設計書 F08.7 (v1.2) §11.1 擬似コード＋ CMP-260909-2152 確定設計 r12 §4。</p>
 *
 * <h2>ロック順（CMP-260909-2152 × CMP-261021-0718 統合。F08.7 §11 「全体のロック順」）</h2>
 * <p>既存の記録・取消・再公開の掃除は、別 TX（REQUIRES_NEW 相当）の<b>最初の SQL</b> で親のスケジュール行を
 * {@link ShiftBudgetPublicationPort#lockPublication} により FOR UPDATE で取り、コミットまで保持する。以後は
 * 割当（ID 昇順 FOR UPDATE）→ 消化（FOR UPDATE）→ 締めイベントの順に取る。締め（Prepare／Commit／Abort）は
 * スケジュール行を取らず 割当 → 消化 → 締めイベント の順なので、全体順序 スケジュール → 割当 → 消化 → 締めイベント を崩さない。</p>
 * <p>予約済みの掃除・記録はシフト行を取得せず、呼び出し元の予算 TX で同じ割当 → 消化 → 締めイベントの順を守る。</p>
 *
 * <h2>記録（{@link #recordSingleConsumption}）</h2>
 * <ol>
 *   <li>スケジュール行を FOR UPDATE（公開中かつイベントの公開世代が現在世代と一致しなければ記録しない）</li>
 *   <li>時給の検証（正数のみ）</li>
 *   <li>勤務枠の行を FOR UPDATE（budget の締め後追加・取消の取消と共有する直列化点）し、生存する締め後追加（ADD）の
 *       枠×人なら記録しない（SKIPPED_COUNTED。CMP-260909-2152 Codex r3 P1-C）</li>
 *   <li>発見（通常 SELECT。ロック集合の決定にのみ使う）</li>
 *   <li>L ＝ {計上先 T} ∪ {発見割当} を ID 昇順で FOR UPDATE</li>
 *   <li>枠×人の生存行を FOR UPDATE で再読し、割当が L 外なら {@link ShiftBudgetLockSetChangedException}（TX 全体ロールバック）</li>
 *   <li>判定表: 印付き行が PREPARED／計上先期間が PREPARED → 遅延（DEFERRED）、計上先期間が CLOSED → SKIPPED_CLOSED、
 *       CONFIRMED 済み → SKIPPED_COUNTED、同世代・同内容の PLANNED → UNCHANGED、それ以外は通常記録</li>
 * </ol>
 *
 * <h2>取消（{@link #cancelForShift}）と再公開の掃除（{@link #cancelOldPlannedForPublication}）</h2>
 * <p>対象は公開世代の上限以下の生存 PLANNED。割当 ID → 消化 ID の順に取消し、同じ TX で割当の消化額を減算する。
 * 非公開なら取消、公開中なら「現在世代かつ現在の担当にある」行だけを残して整合取消する。印付き PLANNED（PREPARED 中）は遅延、
 * Commit 後の CONFIRMED は取消さない（公開失効・整合取消では失敗イベント CANCEL_AFTER_CLOSE）。再公開の掃除は
 * {@code publication_generation < 公開世代} かつ機能有効組織の行に限る。</p>
 */
@Slf4j
@Service
public class ShiftBudgetConsumptionService {

    private static final String DEFAULT_CURRENCY = "JPY";

    /** ロック集合の不一致でやり直す最大試行回数（呼び出し側が数える）。 */
    public static final int MAX_LOCK_ATTEMPTS = 3;

    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetMonthlyCloseEventRepository eventRepository;
    private final ShiftBudgetRecordDeferralRepository deferralRepository;
    private final ShiftBudgetRateQueryRepository rateQueryRepository;
    private final ShiftBudgetFailedEventService failedEventService;
    private final ShiftBudgetLockStepHooks hooks;
    private final ObjectMapper objectMapper;
    private final ShiftBudgetPublicationPort publicationPort;
    /**
     * 締め後に追加（ADD）済みの勤務枠×人の読取（budget の読取。記録 TX に参加してロック付きで読む。CMP-260909-2152 Codex r3 P1-C）。
     */
    private final com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService correctionQueryService;
    /** 既存 LocalDateTime 列と同じ業務壁時計。 */
    private final Clock wallClock;
    /** 記録 TX（名前は試練がトランザクション名で記録 TX を識別するため）。 */
    private final TransactionTemplate recordTx;
    /** 取消・掃除 TX。 */
    private final TransactionTemplate cancelTx;
    /** 互換入口用の汎用 REQUIRES_NEW。 */
    private final TransactionTemplate requiresNewTx;

    public ShiftBudgetConsumptionService(ShiftBudgetConsumptionRepository consumptionRepository,
                                         ShiftBudgetAllocationRepository allocationRepository,
                                         ShiftBudgetMonthlyCloseEventRepository eventRepository,
                                         ShiftBudgetRecordDeferralRepository deferralRepository,
                                         ShiftBudgetRateQueryRepository rateQueryRepository,
                                         ShiftBudgetFailedEventService failedEventService,
                                         ShiftBudgetLockStepHooks hooks,
                                         ObjectMapper objectMapper,
                                         ShiftBudgetPublicationPort publicationPort,
                                         @Qualifier("wallClock") Clock wallClock,
                                         PlatformTransactionManager transactionManager,
                                         com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService
                                                 correctionQueryService) {
        this.consumptionRepository = consumptionRepository;
        this.allocationRepository = allocationRepository;
        this.eventRepository = eventRepository;
        this.deferralRepository = deferralRepository;
        this.rateQueryRepository = rateQueryRepository;
        this.failedEventService = failedEventService;
        this.hooks = hooks;
        this.objectMapper = objectMapper;
        this.publicationPort = publicationPort;
        this.correctionQueryService = correctionQueryService;
        this.wallClock = wallClock;
        this.recordTx = requiresNew(transactionManager, "recordSingleConsumption");
        this.cancelTx = requiresNew(transactionManager, "cancelForShift");
        this.requiresNewTx = requiresNew(transactionManager, "cancelSingleConsumption");
    }

    private static TransactionTemplate requiresNew(PlatformTransactionManager transactionManager, String method) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        template.setName(ShiftBudgetConsumptionService.class.getName() + "." + method);
        return template;
    }

    /** 記録の結果（例外は真の失敗のみ）。 */
    public enum RecordResult {
        /** 新しく記録した（同世代・内容違いの PLANNED を取消して作り直した場合を含む）。 */
        RECORDED,
        /** 同じ公開世代・同内容の PLANNED が既にある（再配送。何も変えない。成功件数・監査に数えない）。 */
        UNCHANGED,
        /** 締めの PREPARED を理由に遅延行へ回した。 */
        DEFERRED,
        /** 計上先期間が締め済みのため記録しない（未計上候補として見える）。 */
        SKIPPED_CLOSED,
        /** 枠×人が既に計上済み（CONFIRMED）。 */
        SKIPPED_COUNTED,
        /** スケジュールが公開中でない（PUBLISHED かつ未論理削除でない）か、イベントの公開世代が現在世代でない。 */
        SKIPPED_NOT_PUBLISHED,
        /**
         * 親ロックの下で読み直した勤務枠が無い・論理削除済み（呼出側が枠を読んだ後に削除された）。何も書かない。
         * 残った PLANNED は既存の取消規則（整合取消・整合バッチ）に任せる（CMP-260909-2152 r20 P2）。
         */
        SKIPPED_SLOT_DELETED
    }

    /**
     * 取消の結果。
     *
     * <p>{@code cancelledByOrganization} は今回実際に取り消した PLANNED 行の件数を、その行が紐づく割当の組織ごとに数えたもの
     * （計上時の組織。F01.2.1 AC-G125）。{@code cancelledAllocationOrganizations} は実際に取り消した行の割当 ID → 組織 ID。
     * 監査ログ・閾値の再判定は取消前の集計ではなくこれを使う（整合取消で有効枠の行が残る・遅延・締め後の行は数えない）。
     * {@code cancelReasonsByOrganization} は同じ行を組織ごと・取消理由ごとに数えたもの（合計は組織ごとの件数と一致する。
     * キーは enum の定義順。CMP-261021-0654）。この区別の導入前に保存した公開清掃の確定結果には無いので、空として読む。</p>
     */
    public record CancelOutcome(int cancelled, int deferred, int cancelAfterClose,
                                Map<Long, Long> cancelledByOrganization,
                                Map<Long, Long> cancelledAllocationOrganizations,
                                Map<Long, Map<ShiftBudgetCancelReason, Long>> cancelReasonsByOrganization) {

        public CancelOutcome {
            cancelledByOrganization = Map.copyOf(cancelledByOrganization);
            cancelledAllocationOrganizations = Map.copyOf(cancelledAllocationOrganizations);
            cancelReasonsByOrganization = cancelReasonsByOrganization == null ? Map.of()
                    : copyReasons(cancelReasonsByOrganization);
        }

        private static Map<Long, Map<ShiftBudgetCancelReason, Long>> copyReasons(
                Map<Long, Map<ShiftBudgetCancelReason, Long>> source) {
            Map<Long, Map<ShiftBudgetCancelReason, Long>> copy = new HashMap<>();
            source.forEach((organizationId, reasons) -> {
                Map<ShiftBudgetCancelReason, Long> ordered = new EnumMap<>(ShiftBudgetCancelReason.class);
                ordered.putAll(reasons);
                copy.put(organizationId, Collections.unmodifiableMap(ordered));
            });
            return Map.copyOf(copy);
        }

        /** 変更なし。 */
        public static CancelOutcome none() {
            return new CancelOutcome(0, 0, 0, Map.of(), Map.of(), Map.of());
        }
    }

    /**
     * 再公開の掃除の結果。{@code accepted=false} は古い公開イベント（現在の公開でない）を拒否したことを表し、
     * 正当な掃除で対象が0件だった場合（{@code accepted=true}）と区別する。
     */
    public record PublicationCleanup(boolean accepted, CancelOutcome cancellation) {
    }

    /**
     * 取消の範囲（公開世代の上限と、再公開の掃除なら掃除対象の世代）。{@code organizationFilter} が null でなければ、
     * その組織（機能有効組織）の割当の行だけを対象にする（再公開の掃除と、公開中のシフトの遅延回収の整合取消。CMP-260909-2152 r13 P1）。
     */
    private record CancelScope(long generationUpperBound, Long publicationGeneration, Set<Long> organizationFilter,
                               boolean deletedSlotsOnly) {
        CancelScope(long generationUpperBound, Long publicationGeneration, Set<Long> organizationFilter) {
            this(generationUpperBound, publicationGeneration, organizationFilter, false);
        }

        boolean publicationCleanup() {
            return publicationGeneration != null;
        }

        boolean excludes(Long organizationId) {
            return organizationFilter != null && (organizationId == null || !organizationFilter.contains(organizationId));
        }
    }

    // ───────────────────────── 記録 ─────────────────────────

    /**
     * 単一 (slot, user) 分の消化を記録する。
     *
     * <p>別 TX の最初の SQL で親のスケジュール行を FOR UPDATE で取り（{@link ShiftBudgetPublicationPort}）、記録のコミットまで
     * 公開状態の変更を待たせる。親が未削除・公開中で、イベントの公開世代が現在世代と一致するときだけ記録する。</p>
     *
     * @param allocationId          計上先の割当 ID（呼出側が勤務日から解決済み）
     * @param shiftScheduleId       シフトスケジュール ID
     * @param slotId                スロット ID
     * @param userId                ユーザー ID
     * @param hourlyRate            適用時給（正数のみ。null・0・負数は消化の読み書きの前に {@link IllegalArgumentException} で拒否する）
     * @param hours                 勤務時間
     * @param workDate              勤務日（勤務枠の slot_date。深夜跨ぎは開始日）
     * @param publicationGeneration 記録対象の公開世代（{@code ShiftPublishedEvent#getPublicationGeneration()}）
     * @return 記録の結果
     * @throws ShiftBudgetLockSetChangedException 発見後にロック対象の割当の集合が変わった（呼び出し側が計上先の解決からやり直す）
     */
    public RecordResult recordSingleConsumption(Long allocationId, Long shiftScheduleId, Long slotId, Long userId,
                                                BigDecimal hourlyRate, BigDecimal hours, LocalDate workDate,
                                                long publicationGeneration) {
        return recordTx.execute(status -> {
            // (0) 最初の SQL で親を FOR UPDATE。現在の公開でないイベントは副作用なしで終える
            var publication = publicationPort.lockPublication(shiftScheduleId);
            if (publication.isEmpty() || !publication.get().accepts(publicationGeneration)) {
                return RecordResult.SKIPPED_NOT_PUBLISHED;
            }
            var record = budgetRecord(allocationId, shiftScheduleId, slotId, userId,
                    hourlyRate, hours, workDate, publicationGeneration);
            // (1) 発見（通常 SELECT。ロック集合の決定にのみ使う）
            List<Long> discovered = consumptionRepository.findLiveAllocationIdsBySlotAndUser(slotId, userId);
            hooks.afterRecordDiscovered(shiftScheduleId, slotId, userId);

            // (1'') 勤務枠×人の計上の直列化点（CMP-260909-2152 Codex r3 P1-C）。発見（通常 SELECT）の後、割当・消化行の
            // ロックより前に取る（budget の締め後追加も「勤務枠 → 消化行」の順に取るので、ロックの順序が揃う）。budget の締め後追加・取消の取消も、自分の
            // 重複検査より前に同じ勤務枠の行を取る。行を取った後に、締め後に追加（ADD）済みの枠×人かをロック付きで読み直し、
            // 生存する ADD があれば予定を作らない（勤務枠が未締めの期間へ移っても、締め後の追加として計上済み。二重計上になる）。
            // 越境の理由: 2つのドメインの TX が同じ勤務枠×人を計上するため、検査と記録を同じ直列化点の内側で行う必要がある。
            // budget の値は読むだけで、budget の表へは書かない（budget の公開 Service 経由。呼出側の TX に参加する）。
            rateQueryRepository.lockSlotForCounting(slotId);
            if (correctionQueryService.liveAddedSlotUsersLocked(List.of(slotId)).contains(
                    new com.mannschaft.app.budget.dto.ShiftBudgetAddedSlotUsers.SlotUser(slotId, userId))) {
                return RecordResult.SKIPPED_COUNTED;
            }
            // 締め後訂正で取り消した原明細（CONFIRMED の消化行は訂正で書き換えないため残る）は計上済みとみなさない
            // （Codex r7 P1）。勤務枠が未締めの期間へ移っていれば、移動先で予定を記録する（取り消した分がどこにも計上されない
            // のを防ぐ）。判定は未計上一覧・ADD の重複検査と同じ規則（budget の訂正行。勤務枠の後・割当より前に共有ロックで読む）
            Set<Long> cancelledOriginals = correctionQueryService.cancelledOriginalsOfSlotUserLocked(slotId, userId);
            var rows = lockAllocationsAndRows(allocationId, slotId, userId, discovered);

            // (4) 現在の勤務枠の勤務日・勤務時間が呼出時の値と一致するか（違えば計上先の解決からやり直す）。
            // CMP-260909-2152 Codex 検分 P2: 勤務日だけでなく時刻の変更も検出する。呼出側が最初に読んだ枠の時間のまま
            // 記録すると、時刻だけ変わった枠でも古い勤務時間×時給が消化額・締め仕訳に残る
            java.util.Optional<ShiftBudgetRateQueryRepository.SlotSchedule> current =
                    rateQueryRepository.findSlotSchedule(slotId);
            // CMP-260909-2152 r20 P2: 枠が見つからなければ（呼出側が枠一覧を読んだ後に削除された）副作用なしでスキップする。
            // 照合を省いて記録すると、削除済みの勤務が古い勤務日・時間のまま未締め期間に再計上される
            if (current.isEmpty()) {
                return RecordResult.SKIPPED_SLOT_DELETED;
            }
            if (!current.get().slotDate().equals(workDate)) {
                throw new ShiftBudgetLockSetChangedException("勤務枠の日付が変わりました: slot=" + slotId);
            }
            if (calculateHours(current.get().startTime(), current.get().endTime()).compareTo(hours) != 0) {
                throw new ShiftBudgetLockSetChangedException("勤務枠の時刻が変わりました: slot=" + slotId);
            }

            return writeLockedBudgetRecord(record, rows, cancelledOriginals);
        });
    }

    /**
     * 予約済みの勤務枠一件について、予算所有の行だけを使って消化を記録する。
     *
     * <p>前提: 調停役はシフト所有 TX で未削除・公開中・現世代と勤務枠の日付・時刻を照合し、
     * その入力を予約で保護した状態で本メソッドへ渡す。予算側の確定結果と消化を書き込む予算 TX に
     * 参加するため、ここからシフトの親、勤務枠、時給は取り直さない。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public RecordResult recordReservedConsumptionInCurrentTransaction(
            Long allocationId, Long shiftScheduleId, Long slotId, Long userId,
            BigDecimal hourlyRate, BigDecimal hours, LocalDate workDate, long reservedGeneration,
            ShiftBudgetSlotCorrectionState corrections) {
        if (reservedGeneration < 0) {
            throw new IllegalArgumentException("予約済みの公開世代は0以上である必要があります");
        }
        Objects.requireNonNull(corrections, "corrections");
        var record = budgetRecord(allocationId, shiftScheduleId, slotId, userId,
                hourlyRate, hours, workDate, reservedGeneration);
        // 締め後訂正（CMP-260909-2152）の状態は、呼出側（予約の非TX窓口が開いた予算 TX）が割当・消化行より前に
        // 共有ロック付きで読んだ値を受け取る（このメソッドは予算所有の行だけを扱い、他ドメインを呼ばない）。
        // 判定は listener 経路（recordSingleConsumption）と同じ: 生存する締め後追加（ADD）のある勤務枠×人は計上済み、
        // 訂正で取り消した原明細は計上済みとみなさない
        if (hasLiveAdd(corrections, slotId, userId)) {
            return RecordResult.SKIPPED_COUNTED;
        }
        var rows = lockRecordRows(allocationId, shiftScheduleId, slotId, userId);
        return writeLockedBudgetRecord(record, rows, corrections.cancelledOriginals());
    }

    /** 生存する締め後追加（ADD）がある勤務枠×人か（listener 経路・未計上一覧・ADD の重複検査と同じ判定の結果を使う）。 */
    private static boolean hasLiveAdd(ShiftBudgetSlotCorrectionState corrections, Long slotId, Long userId) {
        for (ShiftBudgetSlotCorrectionState.LiveAdd add : corrections.liveAdds()) {
            if (Objects.equals(add.slotId(), slotId) && Objects.equals(add.userId(), userId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 割当の訂正後の消化額（閾値判定と同じ式。{@link ThresholdAlertEvaluationService#correctedConsumed}）。
     * 呼出側の予算 TX の中で、割当をロックした後に呼ぶ。訂正差額（丸め前）は TX に入る前に読んだ値を受け取る。
     */
    public BigDecimal correctedLockedConsumedAmount(long allocationId, BigDecimal correctionDelta) {
        BigDecimal cache = allocationRepository.readLockedConsumedAmount(allocationId).orElseThrow();
        return ThresholdAlertEvaluationService.correctedConsumed(consumptionRepository, allocationId, cache,
                correctionDelta == null ? BigDecimal.ZERO : correctionDelta);
    }

    /** 予約で保護した勤務枠の担当者と確定済み時給。 */
    public record ReservedConsumptionInput(long userId, BigDecimal hourlyRate) {
        public ReservedConsumptionInput {
            if (userId <= 0 || hourlyRate == null || hourlyRate.signum() <= 0) {
                throw new IllegalArgumentException("予約済み勤務枠の担当者・時給が不正です");
            }
        }
    }

    /** 個人を識別する情報を含まない、勤務枠の計上結果と閾値到達時点の消化額。 */
    public record ReservedSlotConsumption(Map<RecordResult, Integer> recordCounts,
                                          Map<Integer, BigDecimal> firstThresholdAmounts) {
        public ReservedSlotConsumption {
            recordCounts = Map.copyOf(recordCounts);
            firstThresholdAmounts = Map.copyOf(firstThresholdAmounts);
        }
    }

    /**
     * 一つの予約済み勤務枠の消化を呼び出し元の予算 TX で確定する。
     * 全担当者の割当を昇順でロックし、消化行を再照合してから既存の計上判定を適用する。
     * 計上は予約済み割当順で行い、閾値を最初に満たす計上直後の消化額を保持する。
     * 途中の例外は枠全体をロールバックする。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ReservedSlotConsumption recordReservedSlotInCurrentTransaction(
            long allocationId, long shiftScheduleId, long slotId, BigDecimal hours, LocalDate workDate,
            long reservedGeneration, List<ReservedConsumptionInput> inputs,
            ShiftBudgetSlotCorrectionState corrections, BigDecimal correctionDelta) {
        if (allocationId <= 0 || shiftScheduleId <= 0 || slotId <= 0 || reservedGeneration < 0) {
            throw new IllegalArgumentException("予約済み勤務枠の対象が不正です");
        }
        Objects.requireNonNull(hours, "hours");
        Objects.requireNonNull(workDate, "workDate");
        Objects.requireNonNull(corrections, "corrections");
        List<BudgetRecord> records = List.copyOf(inputs).stream()
                .map(input -> budgetRecord(allocationId, shiftScheduleId, slotId, input.userId(),
                        input.hourlyRate(), hours, workDate, reservedGeneration))
                .toList();
        if (records.isEmpty()) {
            return new ReservedSlotConsumption(Map.of(), Map.of());
        }
        Set<Long> userIds = new TreeSet<>();
        for (BudgetRecord record : records) {
            if (!userIds.add(record.userId())) {
                throw new IllegalArgumentException("一つの勤務枠に同じ担当者の計上入力が複数あります");
            }
        }

        Set<Long> lockedAllocations = new TreeSet<>();
        lockedAllocations.add(allocationId);
        for (Long userId : userIds) {
            lockedAllocations.addAll(consumptionRepository.findLiveAllocationIdsBySlotAndUser(slotId, userId));
            hooks.afterRecordDiscovered(shiftScheduleId, slotId, userId);
        }
        BigDecimal allocatedAmount = null;
        for (Long id : lockedAllocations) {
            ShiftBudgetAllocationEntity allocation = allocationRepository.findByIdForUpdate(id).orElse(null);
            if (id == allocationId) {
                if (allocation == null || allocation.getDeletedAt() != null) {
                    throw new ShiftBudgetLockSetChangedException("計上先の割当が消滅・論理削除されました: allocId=" + allocationId);
                }
                allocatedAmount = allocation.getAllocatedAmount();
            }
        }

        Map<Long, List<ShiftBudgetConsumptionEntity>> rowsByUser = new HashMap<>();
        for (Long userId : userIds) {
            rowsByUser.put(userId, lockCurrentRecordRows(slotId, userId, lockedAllocations));
        }
        Map<RecordResult, Integer> counts = new EnumMap<>(RecordResult.class);
        Map<Integer, BigDecimal> firstThresholdAmounts = new HashMap<>();
        for (BudgetRecord record : records) {
            // 締め後訂正（CMP-260909-2152）: 呼出側が割当より前に共有ロック付きで読んだ状態で、listener 経路と同じく
            // ADD 済みの勤務枠×人は計上済みとし、訂正で取り消した原明細は計上済みとみなさない
            RecordResult result = hasLiveAdd(corrections, slotId, record.userId()) ? RecordResult.SKIPPED_COUNTED
                    : writeLockedBudgetRecord(record, rowsByUser.get(record.userId()), corrections.cancelledOriginals());
            counts.merge(result, 1, Integer::sum);
            if (result == RecordResult.RECORDED) {
                // 閾値は訂正後の消化額で判定する（閾値判定・reader と同じ式。差額は TX の前に整合読取で得た値）
                BigDecimal consumed = correctedLockedConsumedAmount(allocationId, correctionDelta);
                for (int threshold : ThresholdAlertEvaluationService.reachedThresholds(allocatedAmount, consumed)) {
                    firstThresholdAmounts.putIfAbsent(threshold, consumed);
                }
            }
        }
        return new ReservedSlotConsumption(counts, firstThresholdAmounts);
    }

    private record BudgetRecord(Long allocationId, Long shiftScheduleId, Long slotId, Long userId,
                                BigDecimal hourlyRate, BigDecimal hours, LocalDate workDate,
                                long publicationGeneration, BigDecimal amount) {
    }

    private static BudgetRecord budgetRecord(Long allocationId, Long shiftScheduleId, Long slotId, Long userId,
                                             BigDecimal hourlyRate, BigDecimal hours, LocalDate workDate,
                                             long publicationGeneration) {
        // 0円・負数への置換は予算管理を黙って無効化する。消化の読み書き（既存 PLANNED の取消を含む）より前に拒否する。
        // IllegalStateException にしないのは、Listener の個別失敗として failed_event に残すため（CMP-261115-1821）。
        if (hourlyRate == null || hourlyRate.signum() <= 0) {
            throw new IllegalArgumentException("hourlyRate must be positive: slot=" + slotId + ", user=" + userId);
        }
        BigDecimal amount = hourlyRate.multiply(hours).setScale(2, java.math.RoundingMode.HALF_UP);
        return new BudgetRecord(allocationId, shiftScheduleId, slotId, userId,
                hourlyRate, hours, workDate, publicationGeneration, amount);
    }

    /** 割当のID昇順ロック、消化の現在読み取りまで。シフトの値には触れない。 */
    private List<ShiftBudgetConsumptionEntity> lockRecordRows(Long allocationId, Long shiftScheduleId,
                                                              Long slotId, Long userId) {
        // (1) 発見（通常 SELECT。ロック集合の決定にのみ使う）
        List<Long> discovered = consumptionRepository.findLiveAllocationIdsBySlotAndUser(slotId, userId);
        hooks.afterRecordDiscovered(shiftScheduleId, slotId, userId);
        return lockAllocationsAndRows(allocationId, slotId, userId, discovered);
    }

    /** (2) L ＝ {T} ∪ {発見割当} を ID 昇順で FOR UPDATE し、(3) 枠×人の生存行を FOR UPDATE で再読する。 */
    private List<ShiftBudgetConsumptionEntity> lockAllocationsAndRows(Long allocationId, Long slotId, Long userId,
                                                                      List<Long> discovered) {
        Set<Long> lockSet = new TreeSet<>(discovered);
        lockSet.add(allocationId);
        ShiftBudgetAllocationEntity target = null;
        for (Long id : lockSet) {
            ShiftBudgetAllocationEntity locked = allocationRepository.findByIdForUpdate(id).orElse(null);
            if (id.equals(allocationId)) {
                target = locked;
            }
        }
        if (target == null || target.getDeletedAt() != null) {
            throw new ShiftBudgetLockSetChangedException("計上先の割当が消滅・論理削除されました: allocId=" + allocationId);
        }

        return lockCurrentRecordRows(slotId, userId, lockSet);
    }

    /** 枠×人の生存行を FOR UPDATE で再読し、確保した割当の集合と照合する。 */
    private List<ShiftBudgetConsumptionEntity> lockCurrentRecordRows(Long slotId, Long userId,
                                                                    Set<Long> lockedAllocations) {
        List<ShiftBudgetConsumptionEntity> rows = consumptionRepository.lockLiveBySlotAndUser(slotId, userId);
        for (ShiftBudgetConsumptionEntity row : rows) {
            if (!lockedAllocations.contains(row.getAllocationId())) {
                throw new ShiftBudgetLockSetChangedException("発見後に割当の集合が変わりました: slot=" + slotId
                        + ", user=" + userId + ", allocId=" + row.getAllocationId());
            }
        }
        return rows;
    }

    /** 共有する所有予算内の書込み。既存経路は元の位置で勤務枠照合を済ませてから呼ぶ。 */
    private RecordResult writeLockedBudgetRecord(BudgetRecord record, List<ShiftBudgetConsumptionEntity> rows,
                                                 Set<Long> cancelledOriginals) {
        ShiftBudgetConsumptionEntity existingPlanned = null;
        for (ShiftBudgetConsumptionEntity row : rows) {
            if (row.getStatus() == ShiftBudgetConsumptionStatus.CONFIRMED) {
                // 締め後訂正で取り消した原明細は計上済みとみなさない（CMP-260909-2152 Codex r7 P1）
                if (cancelledOriginals.contains(row.getId())) {
                    continue;
                }
                return RecordResult.SKIPPED_COUNTED;
            }
            existingPlanned = row;
        }

        // 印付き行: そのイベントが PREPARED なら取消も作成もせず遅延
        if (existingPlanned != null && existingPlanned.getCloseEventId() != null) {
            ShiftBudgetMonthlyCloseEventEntity marked = eventRepository
                    .findByIdForUpdate(existingPlanned.getCloseEventId()).orElse(null);
            if (marked != null && marked.getState() == ShiftBudgetCloseEventState.PREPARED) {
                defer(record.shiftScheduleId(), marked.getId());
                return RecordResult.DEFERRED;
            }
        }

        // 計上先期間の締めイベント（work_date を含む期間。月キーでなく固定済み期間の範囲で引く）
        List<ShiftBudgetMonthlyCloseEventEntity> covering = eventRepository.findCoveringDateShared(
                record.allocationId(), record.workDate(),
                List.of(ShiftBudgetCloseEventState.PREPARED, ShiftBudgetCloseEventState.CLOSED));
        for (ShiftBudgetMonthlyCloseEventEntity e : covering) {
            if (e.getState() == ShiftBudgetCloseEventState.PREPARED) {
                defer(record.shiftScheduleId(), e.getId());
                return RecordResult.DEFERRED;
            }
        }
        if (!covering.isEmpty()) {
            return RecordResult.SKIPPED_CLOSED;
        }

        if (existingPlanned != null && existingPlanned.getPublicationGeneration() != record.publicationGeneration()) {
            // 機能有効組織の旧世代は記録の前に掃除済み（cancelOldPlannedForPublication）。残っているのは機能 OFF 組織などの
            // 旧行で、それは消さずにこの枠×人を個別失敗にする（CMP-261021-0718）
            throw new IllegalStateException("Old planned consumption remains: shift=" + record.shiftScheduleId()
                    + ", slot=" + record.slotId() + ", user=" + record.userId());
        }

        // 同世代・同内容の PLANNED が既にあれば何もしない（再配送。取消→再作成しても結果は同じで、取消履歴を無意味に増やすだけ）。
        // 同内容は 割当・勤務日・金額に加え、時給スナップショットと勤務時間も一致すること（CMP-260909-2152 α 検分 P2-1）。
        // 金額だけで判定すると 1,000円×4h → 2,000円×2h のような同額の再公開で古い時給・勤務時間が残り、
        // 勤務時間の集計（ShiftBudgetSummaryService）と記録時給の表示（#4527）が誤る。
        if (existingPlanned != null && isSameContent(existingPlanned, record)) {
            return RecordResult.UNCHANGED;
        }

        // (1') 同世代で内容の変わった既存 PLANNED → CANCELLED 遷移 + consumed_amount 減算（同じ TX）
        if (existingPlanned != null) {
            claimCancel(existingPlanned.getId(), existingPlanned.getAllocationId(), existingPlanned.getAmount(),
                    ShiftBudgetCancelReason.RE_PUBLISHED);
        }

        // (3') 新規 PLANNED INSERT ＋ (4') consumed_amount 加算
        consumptionRepository.save(ShiftBudgetConsumptionEntity.builder()
                .allocationId(record.allocationId())
                .shiftId(record.shiftScheduleId())
                .publicationGeneration(record.publicationGeneration())
                .slotId(record.slotId())
                .workDate(record.workDate())
                .userId(record.userId())
                .hourlyRateSnapshot(record.hourlyRate())
                .hours(record.hours())
                .amount(record.amount())
                .currency(DEFAULT_CURRENCY)
                .status(ShiftBudgetConsumptionStatus.PLANNED)
                .recordedAt(LocalDateTime.now(wallClock))
                .build());
        requireAllocationUpdate(allocationRepository.incrementConsumedAmount(record.allocationId(), record.amount()),
                record.allocationId());
        log.debug("消化を新規記録: allocation={}, slot={}, user={}, hours={}, amount={}, generation={}",
                record.allocationId(), record.slotId(), record.userId(), record.hours(), record.amount(), record.publicationGeneration());
        return RecordResult.RECORDED;
    }

    /** 既存 PLANNED が、これから記録する内容（割当・勤務日・時給・勤務時間・金額）と同じか。数値は scale を無視して比べる。 */
    private static boolean isSameContent(ShiftBudgetConsumptionEntity existing, BudgetRecord record) {
        return existing.getAllocationId().equals(record.allocationId())
                && record.workDate().equals(existing.getWorkDate())
                && sameNumber(record.hourlyRate(), existing.getHourlyRateSnapshot())
                && sameNumber(record.hours(), existing.getHours())
                && sameNumber(record.amount(), existing.getAmount());
    }

    private static boolean sameNumber(BigDecimal a, BigDecimal b) {
        return a != null && b != null && a.compareTo(b) == 0;
    }

    /** シフト×締めイベントの遅延行を作る（既にあれば何もしない）。 */
    private void defer(Long shiftId, UUID closeEventId) {
        deferralRepository.insertPendingIgnore(UuidBytes.toBytes(UuidV7.generate()), shiftId, UuidBytes.toBytes(closeEventId));
        log.info("F08.7 遅延記録: 締めの PREPARED を理由に記録・取消を遅延: shiftId={}, eventId={}", shiftId, closeEventId);
    }

    /**
     * 生存 PLANNED を CANCELLED へ claim し、claim できたときだけ同じ TX で割当の消化額を減算する。
     * 減算の更新が1件でなければ例外で claim ごと巻き戻す（CMP-261021-0718）。CANCELLED は一意制約の対象外（active_status）なので
     * 同じ枠×人の取消履歴は退避せずに全件残る。
     *
     * @return claim できたか
     */
    private boolean claimCancel(Long consumptionId, Long allocationId, BigDecimal amount, ShiftBudgetCancelReason reason) {
        if (consumptionRepository.cancelPlannedById(consumptionId, reason, LocalDateTime.now(wallClock)) != 1) {
            return false;
        }
        requireAllocationUpdate(allocationRepository.decrementConsumedAmount(allocationId, amount), allocationId);
        return true;
    }

    private static void requireAllocationUpdate(int updated, Long allocationId) {
        if (updated != 1) {
            throw new IllegalStateException("Allocation update failed: allocation=" + allocationId);
        }
    }

    // ───────────────────────── 取消 ─────────────────────────

    /**
     * 世代を持たない既存呼出元の互換入口。移行前の公開世代 0 の PLANNED だけを取り消す（CMP-261021-0718）。
     *
     * @return キャンセルした件数
     */
    public int cancelAllForShift(Long shiftScheduleId) {
        return cancelAllForShift(shiftScheduleId, 0L).cancelled();
    }

    /**
     * イベント・候補選択時の公開世代を上限に取り消す（公開取消・アーカイブ・論理削除のリスナー、整合バッチの入口）。
     * 上限を超える（待機中に再公開された）新世代の消化には触れない。親が不在・論理削除済みでも取消できる。
     */
    public CancelOutcome cancelAllForShift(Long shiftScheduleId, long generationUpperBound) {
        return cancelForShift(shiftScheduleId, generationUpperBound);
    }

    /**
     * 取消（非公開なら PLANNED を取消、公開中なら現在世代かつ現在の担当にある行を残して整合取消）。公開取消リスナー経路・遅延回収経路・
     * 整合バッチの共通の入口。ロック集合の不一致は最大 {@value #MAX_LOCK_ATTEMPTS} 回やり直し、尽きたら例外。
     *
     * @param generationUpperBound 取消対象の公開世代の上限（これを超える世代の行には触れない）
     */
    public CancelOutcome cancelForShift(Long shiftScheduleId, long generationUpperBound) {
        return runCancel(shiftScheduleId, new CancelScope(generationUpperBound, null, null));
    }

    /**
     * 孤児消化の整合バッチの入口（CMP-260909-2152 r18 P2-1）。シフトが公開中なら、<b>論理削除された勤務枠</b>の消化だけを取り消す
     * （有効な枠の消化には触れない。機能 OFF 組織の旧世代 PLANNED は再公開の掃除が意図的に残しており、再計上もされないため、
     * 無関係な枠の削除で取り消すと残高だけが減る。担当を外された人の消化は割当解除の整合が扱う）。
     * 公開中でない（アーカイブ・論理削除・公開取消）シフトは {@link #cancelForShift} と同じく生存 PLANNED を取り消す。
     *
     * @param generationUpperBound 取消対象の公開世代の上限（候補選択時の公開世代）
     */
    public CancelOutcome cancelOrphansForShift(Long shiftScheduleId, long generationUpperBound) {
        return runCancel(shiftScheduleId, new CancelScope(generationUpperBound, null, null, true));
    }

    /**
     * {@link #cancelForShift} と同じ取消・整合取消を、指定組織（呼出側が組織別の機能フラグで絞った機能有効組織）の割当の行だけに行う。
     * 公開中のシフトの遅延回収が使う（CMP-260909-2152 r13 P1）。再公開の掃除（{@link #cancelOldPlannedForPublication}）と同じく、
     * 機能 OFF 組織の旧世代 PLANNED と実額は残す（後続の公開リスナーも OFF 組織には再計上しないため、取り消すと残高だけが減る）。
     *
     * @param organizationIds 対象にする組織（空なら何も取り消さない）
     */
    public CancelOutcome cancelForShiftInOrganizations(Long shiftScheduleId, long generationUpperBound,
                                                       Set<Long> organizationIds) {
        return runCancel(shiftScheduleId, new CancelScope(generationUpperBound, null, Set.copyOf(organizationIds)));
    }

    /**
     * 新しい公開の記録の前に、機能有効組織の旧世代（{@code publication_generation < 公開世代}）の PLANNED を、
     * 取り外された枠・利用者の分も含めて取り消す（CMP-261021-0718 の再公開の掃除を α の取消経路で行う）。
     *
     * <p>親を最初に FOR UPDATE し、イベントの公開世代が現在の公開でなければ {@code accepted=false} で何もしない。
     * 締め中に印の付いた行（PREPARED）は遅延行へ回し、CONFIRMED は取り消さない。機能 OFF 組織の旧行と実額は残す。</p>
     */
    public PublicationCleanup cancelOldPlannedForPublication(Long shiftScheduleId, long publicationGeneration,
                                                            Set<Long> enabledOrganizationIds) {
        CancelScope scope = new CancelScope(publicationGeneration - 1, publicationGeneration,
                Set.copyOf(enabledOrganizationIds));
        CancelOutcome outcome = runCancel(shiftScheduleId, scope);
        return outcome == null ? new PublicationCleanup(false, CancelOutcome.none()) : new PublicationCleanup(true, outcome);
    }

    /**
     * 予約済み公開世代より古い、機能有効組織の PLANNED だけを取り消す。
     *
     * <p>前提: 調停役がシフト所有 TX で公開世代を予約し、まだ解放していない。
     * 調停役が開始した予算所有 TX に参加し、消化・減算・遅延と呼出側の確定結果をまとめて確定する。
     * 親・枠・担当は一切照会しない。対象は厳密に旧世代なので、現在の担当とは突き合わせない。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CancelOutcome cancelReservedOldPlannedInCurrentTransaction(Long shiftScheduleId, long reservedGeneration,
                                                                       Set<Long> enabledOrganizationIds) {
        if (reservedGeneration < 0) {
            throw new IllegalArgumentException("予約済みの公開世代は0以上である必要があります");
        }
        CancelScope scope = new CancelScope(reservedGeneration - 1, reservedGeneration,
                Set.copyOf(enabledOrganizationIds));
        var locked = lockCancellationRows(shiftScheduleId);
        if (locked.isEmpty()) {
            return CancelOutcome.none();
        }
        // 再公開の掃除は締め後の取消を促さないので、締め後訂正の状態は読まない（cancelOnce と同じ。CMP-260909-2152）
        return cancelBudgetRows(shiftScheduleId, scope, locked.orElseThrow(), true, reservedGeneration,
                null, Set.of(), null, ShiftBudgetSlotCorrectionState.EMPTY, 0, List.of());
    }

    /** シフト所有の有効な予約で読み取った勤務枠と担当者の組。 */
    public record ReservedAssignee(long slotId, long userId) {}

    /**
     * 公開中の締め待ち回収の整合取消を、予約で保護した現在の全割当を使って行う。
     * 予算行の取消、締め後の訂正依頼、遅延と呼び出し側の確定結果を同じ所有 TX で確定する。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public CancelOutcome cancelReservedDeferralInCurrentTransaction(
            long shiftScheduleId, long reservedGeneration, Set<Long> enabledOrganizationIds,
            Set<ReservedAssignee> currentAssignees, ShiftBudgetSlotCorrectionState corrections) {
        if (shiftScheduleId <= 0 || reservedGeneration < 0) {
            throw new IllegalArgumentException("予約済みのシフト親または公開世代が不正です");
        }
        Objects.requireNonNull(corrections, "corrections");
        Set<Long> organizations = Set.copyOf(enabledOrganizationIds);
        if (organizations.isEmpty()) {
            return CancelOutcome.none();
        }
        Set<String> currentPairs = new HashSet<>();
        for (ReservedAssignee assignee : Set.copyOf(currentAssignees)) {
            currentPairs.add(assignee.slotId() + ":" + assignee.userId());
        }
        List<FailureNote> notes = new ArrayList<>();
        var scope = new CancelScope(reservedGeneration, null, organizations);
        // 締め後訂正の状態（CMP-260909-2152）は、呼出側が割当・消化行のロックより前に共有ロック付きで読んだ値を受け取る。
        // cancelOnce の整合取消と同じく、訂正で取り消した原明細には締め後の取消を促さず、締め後追加（ADD）だけで計上した
        // 勤務には促す（予約で保護した現在の担当に残る勤務枠×人は対象外）
        int afterClose = noteLiveAddsAfterClose(shiftScheduleId, scope, true, currentPairs, null, corrections, notes);
        var locked = lockCancellationRows(shiftScheduleId);
        CancelOutcome outcome = locked.isEmpty()
                ? (afterClose == 0 ? CancelOutcome.none() : new CancelOutcome(0, 0, afterClose, Map.of(), Map.of(), Map.of()))
                : cancelBudgetRows(shiftScheduleId, scope, locked.orElseThrow(), true, reservedGeneration,
                        null, currentPairs, null, corrections, afterClose, notes);
        for (FailureNote note : notes) {
            failedEventService.recordFailureInCurrentTransaction(note.organizationId(),
                    ShiftBudgetFailedEventType.MONTHLY_CLOSE, note.allocationId(), note.payload(), note.message());
        }
        return outcome;
    }

    /** 取消の本体。掃除の不受理は null を返す。 */
    private CancelOutcome runCancel(Long shiftScheduleId, CancelScope scope) {
        ShiftBudgetLockSetChangedException last = null;
        for (int attempt = 1; attempt <= MAX_LOCK_ATTEMPTS; attempt++) {
            List<FailureNote> notes = new ArrayList<>();
            try {
                CancelOutcome outcome = cancelTx.execute(status -> cancelOnce(shiftScheduleId, scope, notes));
                recordNotes(notes);
                return outcome;
            } catch (ShiftBudgetLockSetChangedException e) {
                last = e;
            }
        }
        throw last;
    }

    private CancelOutcome cancelOnce(Long shiftId, CancelScope scope, List<FailureNote> notes) {
        // 最初の SQL で親を FOR UPDATE（記録・公開遷移と直列化。親が無くても取消は続ける）
        var publication = publicationPort.lockPublication(shiftId);
        boolean published = publication.isPresent() && publication.get().published();
        hooks.afterCancelScheduleRead(shiftId, publication.isEmpty() ? "DELETED" : (published ? "PUBLISHED" : "NOT_PUBLISHED"));
        if (scope.publicationCleanup()
                && (publication.isEmpty() || !publication.get().accepts(scope.publicationGeneration()))) {
            return null;
        }
        long currentGeneration = publication.map(ShiftBudgetPublicationPort.PublicationState::publicationGeneration)
                .orElse(-1L);
        Set<String> currentPairs = published ? currentPairs(shiftId) : Set.of();
        // 公開中のシフトの孤児整合は、論理削除された勤務枠の行だけを対象にする（r18 P2-1）
        Set<Long> deletedSlots = scope.deletedSlotsOnly() && published
                ? consumptionRepository.findDeletedSlotIdsBySchedule(shiftId).stream().map(Number::longValue)
                        .collect(java.util.stream.Collectors.toSet())
                : null;
        // 締め後訂正の状態（CMP-260909-2152 Codex r10 P2）。公開失効・担当外の整合取消で締め後の取消を促す対象は、実質的に
        // 生きている締め後の明細だけ: 最新の訂正で取り消した原明細（CONFIRMED の消化行は訂正で書き換えないため残る）は除き、
        // 締め後追加（ADD）だけで計上した勤務（消化行が無い）は加える。判定は予定記録・未計上一覧・ADD の重複検査と同じ規則。
        // 訂正行はスケジュールの後・割当と消化行より前に共有ロックで読む（訂正の書込み TX は訂正行の後に消化行を読む）。
        // 再公開の掃除は締め後の取消を促さないので読まない
        ShiftBudgetSlotCorrectionState corrections = scope.publicationCleanup()
                ? ShiftBudgetSlotCorrectionState.EMPTY
                : correctionQueryService.correctionStateOfSlotsLocked(rateQueryRepository.findAllSlotIdsBySchedule(shiftId)
                        .stream().map(Number::longValue).toList());
        int afterClose = noteLiveAddsAfterClose(shiftId, scope, published, currentPairs, deletedSlots, corrections, notes);

        var locked = lockCancellationRows(shiftId);
        if (locked.isEmpty()) {
            return afterClose == 0 ? CancelOutcome.none()
                    : new CancelOutcome(0, 0, afterClose, Map.of(), Map.of(), Map.of());
        }

        ShiftBudgetCancelReason withdrawnReason = published ? null : withdrawnReason(publication);
        return cancelBudgetRows(shiftId, scope, locked.orElseThrow(), published, currentGeneration,
                withdrawnReason, currentPairs, deletedSlots, corrections, afterClose, notes);
    }

    /**
     * 公開中でない親の取消理由。発生経路（どのイベントか）ではなく、取消処理が親を FOR UPDATE で読んだ時点の状態で決める
     * （CMP-261021-0654）。締め中の遅延回収と孤児整合バッチは同じ取消処理を通り、発生経路を持たないため。非同期配送なので
     * 発生経路と異なり得る（公開取消のイベントを処理する前に削除されると {@code SHIFT_DELETED} になる、など）。
     */
    private static ShiftBudgetCancelReason withdrawnReason(
            Optional<ShiftBudgetPublicationPort.PublicationState> publication) {
        if (publication.isEmpty()) {
            return ShiftBudgetCancelReason.SHIFT_DELETED;
        }
        return publication.get().archived()
                ? ShiftBudgetCancelReason.SHIFT_ARCHIVED : ShiftBudgetCancelReason.SHIFT_UNPUBLISHED;
    }

    private record LockedCancellationRows(Map<Long, ShiftBudgetAllocationEntity> allocations,
                                          List<ShiftBudgetConsumptionEntity> rows) {
    }

    /** 自領の割当と消化だけを順に取得する。 */
    private Optional<LockedCancellationRows> lockCancellationRows(Long shiftId) {
        List<Long> discovered = consumptionRepository.findLiveAllocationIdsByShift(shiftId);
        if (discovered.isEmpty()) {
            return Optional.empty();
        }
        Set<Long> lockSet = new TreeSet<>(discovered);
        Map<Long, ShiftBudgetAllocationEntity> locked = new java.util.HashMap<>();
        for (Long id : lockSet) {
            allocationRepository.findByIdForUpdate(id).ifPresent(a -> locked.put(a.getId(), a));
        }
        List<ShiftBudgetConsumptionEntity> rows = new ArrayList<>(consumptionRepository.lockLiveByShift(shiftId));
        for (ShiftBudgetConsumptionEntity row : rows) {
            if (!lockSet.contains(row.getAllocationId())) {
                throw new ShiftBudgetLockSetChangedException("発見後に割当の集合が変わりました: shift=" + shiftId
                        + ", allocId=" + row.getAllocationId());
            }
        }
        // 取消（claim）は全経路共通の 割当 ID → 消化 ID の順（CMP-261021-0718 AC-2）
        rows.sort(Comparator.comparing(ShiftBudgetConsumptionEntity::getAllocationId)
                .thenComparing(ShiftBudgetConsumptionEntity::getId));
        return Optional.of(new LockedCancellationRows(locked, rows));
    }

    /** 取消の判定に必要なシフト値は引数として固定し、この処理内からは予算所有の行だけを扱う。 */
    private CancelOutcome cancelBudgetRows(Long shiftId, CancelScope scope, LockedCancellationRows locked,
                                           boolean published, long currentGeneration,
                                           ShiftBudgetCancelReason withdrawnReason, Set<String> currentPairs,
                                           Set<Long> deletedSlots, ShiftBudgetSlotCorrectionState corrections,
                                           int afterCloseOfAdds, List<FailureNote> notes) {
        int cancelled = 0;
        int deferred = 0;
        // 締め後追加（ADD）だけで計上した勤務の取消依頼の件数から数え始める（CMP-260909-2152 Codex r10 P2）
        int afterClose = afterCloseOfAdds;
        Map<Long, Long> cancelledByOrganization = new java.util.LinkedHashMap<>();
        Map<Long, Long> cancelledAllocationOrganizations = new java.util.LinkedHashMap<>();
        Map<Long, Map<ShiftBudgetCancelReason, Long>> cancelReasonsByOrganization = new java.util.LinkedHashMap<>();
        for (ShiftBudgetConsumptionEntity row : locked.rows()) {
            if (row.getPublicationGeneration() > scope.generationUpperBound()) {
                continue;
            }
            if (deletedSlots != null && !deletedSlots.contains(row.getSlotId())) {
                continue;
            }
            ShiftBudgetAllocationEntity allocation = locked.allocations().get(row.getAllocationId());
            Long organizationId = allocation == null ? null : allocation.getOrganizationId();
            if (scope.excludes(organizationId)) {
                continue;
            }
            boolean pairAssigned = published && currentPairs.contains(row.getSlotId() + ":" + row.getUserId());
            if (row.getStatus() == ShiftBudgetConsumptionStatus.CONFIRMED) {
                // 締め後の行は取り消さない。再公開の掃除・担当中の枠では黙って残し（記録側が SKIPPED_COUNTED にする）、
                // 公開失効・担当外の整合取消では訂正の CANCEL を促す失敗イベントを残す（訂正で取り消し済みの原明細は除く。Codex r10 P2）
                if (!scope.publicationCleanup() && !pairAssigned && allocation != null
                        && !corrections.cancelledOriginals().contains(row.getId())) {
                    notes.add(new FailureNote(organizationId, allocation.getId(), "CANCEL_AFTER_CLOSE",
                            row.getSlotId(), row.getUserId(), shiftId));
                    afterClose++;
                }
                continue;
            }
            if (pairAssigned && row.getPublicationGeneration() == currentGeneration) {
                continue;
            }
            if (row.getCloseEventId() != null) {
                ShiftBudgetMonthlyCloseEventEntity marked = eventRepository.findByIdForUpdate(row.getCloseEventId()).orElse(null);
                if (marked != null && marked.getState() == ShiftBudgetCloseEventState.PREPARED) {
                    defer(shiftId, marked.getId());
                    deferred++;
                    continue;
                }
            }
            ShiftBudgetCancelReason reason = scope.publicationCleanup()
                    || (published && row.getPublicationGeneration() < currentGeneration)
                    ? ShiftBudgetCancelReason.RE_PUBLISHED
                    : (published ? ShiftBudgetCancelReason.USER_UNASSIGNED : withdrawnReason);
            if (!claimCancel(row.getId(), row.getAllocationId(), row.getAmount(), reason)) {
                continue;
            }
            cancelled++;
            cancelledByOrganization.merge(organizationId, 1L, Long::sum);
            cancelledAllocationOrganizations.put(row.getAllocationId(), organizationId);
            cancelReasonsByOrganization.computeIfAbsent(organizationId, k -> new EnumMap<>(ShiftBudgetCancelReason.class))
                    .merge(reason, 1L, Long::sum);
        }
        if (cancelled > 0) {
            log.info("シフトの公開失効・担当変更・再公開に伴い PLANNED 消化を {} 件キャンセル: shift={}", cancelled, shiftId);
        }
        return new CancelOutcome(cancelled, deferred, afterClose, cancelledByOrganization,
                cancelledAllocationOrganizations, cancelReasonsByOrganization);
    }

    /**
     * 締め後追加（ADD）だけで計上した勤務（消化行が無い）のうち、公開失効・担当外になったものに、訂正の CANCEL を促す
     * 失敗イベントを残す（CMP-260909-2152 Codex r10 P2。CONFIRMED の消化行と同じ扱い）。再公開の掃除・担当中の勤務枠×人は
     * 対象外。公開中のシフトの孤児整合は論理削除された勤務枠だけ。計上先の組織は割当から引く（割当数に依らず1クエリ）。
     *
     * @return 失敗イベントを残した件数
     */
    private int noteLiveAddsAfterClose(Long shiftId, CancelScope scope, boolean published, Set<String> currentPairs,
                                       Set<Long> deletedSlots, ShiftBudgetSlotCorrectionState corrections,
                                       List<FailureNote> notes) {
        if (scope.publicationCleanup() || corrections.liveAdds().isEmpty()) {
            return 0;
        }
        List<ShiftBudgetSlotCorrectionState.LiveAdd> targets = new ArrayList<>();
        for (ShiftBudgetSlotCorrectionState.LiveAdd add : corrections.liveAdds()) {
            if (deletedSlots != null && !deletedSlots.contains(add.slotId())) {
                continue;
            }
            if (published && currentPairs.contains(add.slotId() + ":" + add.userId())) {
                continue;
            }
            if (add.allocationId() != null) {
                targets.add(add);
            }
        }
        if (targets.isEmpty()) {
            return 0;
        }
        Map<Long, Long> organizationOf = new java.util.HashMap<>();
        for (ShiftBudgetAllocationEntity a : allocationRepository.findAllById(
                targets.stream().map(ShiftBudgetSlotCorrectionState.LiveAdd::allocationId).distinct().toList())) {
            organizationOf.put(a.getId(), a.getOrganizationId());
        }
        int noted = 0;
        for (ShiftBudgetSlotCorrectionState.LiveAdd add : targets) {
            Long organizationId = organizationOf.get(add.allocationId());
            if (organizationId == null || scope.excludes(organizationId)) {
                continue;
            }
            notes.add(new FailureNote(organizationId, add.allocationId(), "CANCEL_AFTER_CLOSE", add.slotId(), add.userId(),
                    shiftId));
            noted++;
        }
        return noted;
    }

    /** シフトの現在の有効な (slot, user) 集合（"slotId:userId"）。 */
    private Set<String> currentPairs(Long shiftId) {
        Set<String> pairs = new HashSet<>();
        for (Object[] r : rateQueryRepository.findSlotAssignments(shiftId)) {
            Long slotId = ((Number) r[0]).longValue();
            String json = r[1] == null ? null : String.valueOf(r[1]);
            if (json == null || json.isBlank()) {
                continue;
            }
            try {
                List<Long> users = objectMapper.readValue(json, new TypeReference<List<Long>>() {
                });
                for (Long u : users) {
                    pairs.add(slotId + ":" + u);
                }
            } catch (Exception e) {
                log.warn("F08.7 取消: assigned_user_ids デシリアライズ失敗: slot={}, json={}", slotId, json, e);
            }
        }
        return pairs;
    }

    /**
     * 旧消化の計上先の組織 ID（再公開の掃除の前に、機能フラグを判定する組織を集めるための参照。取消・親ロックは行わない）。
     */
    public List<Long> findOlderPlannedOrganizationIds(Long shiftScheduleId, long publicationGeneration) {
        if (publicationGeneration == 0) {
            return List.of();
        }
        return consumptionRepository.findPlannedCancellationRows(shiftScheduleId, publicationGeneration - 1).stream()
                .map(ShiftBudgetConsumptionRepository.PlannedCancellationRow::getOrganizationId).distinct().toList();
    }

    /** スケジュールの生存する消化（予定・確定）の勤務枠（予約経路の整合取消が締め後訂正の状態を読む範囲。ロックしない）。 */
    public List<Long> findLiveSlotIdsOfShift(long shiftScheduleId) {
        return consumptionRepository.findLiveSlotIdsByShift(shiftScheduleId);
    }

    /** スケジュールの生存する消化の割当（予約経路の清掃の閾値判定に使う訂正差額を TX の前に読む範囲。ロックしない）。 */
    public List<Long> findLiveAllocationIdsOfShift(long shiftScheduleId) {
        return consumptionRepository.findLiveAllocationIdsByShift(shiftScheduleId);
    }

    /** 締め待ち回収の整合取消前に、生存する消化の組織の機能状態を解決するための入力を返す。 */
    public List<Long> findLiveConsumptionOrganizationIds(long shiftScheduleId) {
        return consumptionRepository.findLiveAllocationRowsByShiftId(shiftScheduleId).stream()
                .map(ShiftBudgetConsumptionRepository.PlannedAllocationRow::getOrganizationId)
                .filter(Objects::nonNull).distinct().toList();
    }

    private record FailureNote(Long organizationId, Long allocationId, String operation, Long slotId, Long userId, Long shiftId) {
        Map<String, Object> payload() {
            Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("operation", operation);
            payload.put("allocation_id", allocationId);
            payload.put("shift_schedule_id", shiftId);
            payload.put("slot_id", slotId);
            payload.put("user_id", userId);
            return payload;
        }

        String message() {
            return operation + ": 締め後の取消は訂正の CANCEL で対応してください（slot=" + slotId
                    + ", user=" + userId + "）";
        }
    }

    /** TX の外で失敗イベントを残す（取消 TX のロールバックで消えず、リトライで重複しない）。 */
    private void recordNotes(List<FailureNote> notes) {
        for (FailureNote n : notes) {
            try {
                failedEventService.recordFailure(n.organizationId(), ShiftBudgetFailedEventType.MONTHLY_CLOSE, n.allocationId(),
                        n.payload(), n.message());
            } catch (Exception e) {
                log.error("F08.7 取消: 失敗イベントの記録に失敗: {}", n, e);
            }
        }
    }

    // ───────────────────────── 補助 ─────────────────────────

    /**
     * 勤務時間を計算する（深夜跨ぎ対応: end_time が start_time より早ければ + 24h）。
     *
     * <p>設計書 §11 「月跨ぎシフト（深夜跨ぎ）」: 22:00-翌03:00 は 5 時間として開始日属する月に全額計上する。</p>
     */
    public static BigDecimal calculateHours(LocalTime startTime, LocalTime endTime) {
        LocalDateTime start = LocalDateTime.of(LocalDate.now(), startTime);
        LocalDateTime end = LocalDateTime.of(LocalDate.now(), endTime);
        if (!end.isAfter(start)) {
            end = end.plusDays(1);
        }
        long minutes = java.time.Duration.between(start, end).toMinutes();
        return BigDecimal.valueOf(minutes)
                .divide(BigDecimal.valueOf(60), 2, java.math.RoundingMode.HALF_UP);
    }

    /**
     * 指定の勤務枠×人の、締め後に計上が生きている明細の件数（読み取りだけ。CMP-260909-2152 Codex r10 P1）。
     *
     * <p>締め済み（CONFIRMED）の消化行のうち最新の訂正で取り消されていないものと、生存する締め後追加（ADD）を数える。
     * V307 で確定の一意性を「締めごとに1件」にしたため、原明細を訂正で取り消した勤務枠が別の期間で再び確定すると、
     * 同じ勤務枠×人に CONFIRMED が複数残る（単一行の検索は使えない）。生死の判定は予定記録・未計上一覧・ADD の重複検査と
     * 同じ規則（budget の訂正行）。勤務枠×人あたり3クエリ。</p>
     */
    public int countLiveCloseCounted(Long slotId, Long userId) {
        List<ShiftBudgetConsumptionEntity> confirmed = consumptionRepository
                .findBySlotIdAndUserIdAndStatusAndDeletedAtIsNullOrderByIdAsc(slotId, userId,
                        ShiftBudgetConsumptionStatus.CONFIRMED);
        int live = 0;
        if (!confirmed.isEmpty()) {
            Set<Long> cancelled = correctionQueryService.cancelledOriginals(
                    confirmed.stream().map(ShiftBudgetConsumptionEntity::getId).toList());
            for (ShiftBudgetConsumptionEntity row : confirmed) {
                if (!cancelled.contains(row.getId())) {
                    live++;
                }
            }
        }
        if (correctionQueryService.liveAddedSlotUsers(List.of(slotId))
                .contains(new com.mannschaft.app.budget.dto.ShiftBudgetAddedSlotUsers.SlotUser(slotId, userId))) {
            live++;
        }
        return live;
    }

    /**
     * 単一 (slot, user) の取消の結果（CMP-261125-2115 の割当解除の取消部品 {@code ShiftBudgetAssignmentRemovalService} へ返す）。
     *
     * <p>監査ログと閾値の再評価は、実際に claim した行の組織・割当だけで行う（締め中の印で遅延した行は数えない）。</p>
     *
     * @param cancelledCount            実際に取り消した PLANNED 消化の件数
     * @param countsByOrganization      組織 ID → 取消件数
     * @param organizationsByAllocation 割当 ID → 組織 ID
     */
    public record CancellationResult(int cancelledCount, Map<Long, Long> countsByOrganization,
                                     Map<Long, Long> organizationsByAllocation) {

        public CancellationResult {
            countsByOrganization = Map.copyOf(countsByOrganization);
            organizationsByAllocation = Map.copyOf(organizationsByAllocation);
        }

        /** 変更なしを表す。 */
        public static CancellationResult empty() {
            return new CancellationResult(0, Map.of(), Map.of());
        }
    }

    /**
     * 単一 (slot, user) の PLANNED 消化を CANCELLED 遷移し、{@code allocation.consumed_amount} を減算する。
     *
     * <p>消化行の状態遷移と割当の減算は同一 TX で対にする（片方だけ SQL で行うと残高が壊れる）。
     * claim できた行だけ減算するので、同じ (slot, user) を繰り返し取り消しても二重に減らない（冪等）。
     * CONFIRMED（月次締め済み）は対象にしない。締め中（PREPARED）の印が付いた行は取り消さずに遅延行へ回す
     * （F08.7 の締めの印の遅延。遅延回収の整合取消が、割当から外れた (slot, user) として後で取り消す）。</p>
     *
     * <p>ロック順は F08.7 の共通順（スケジュール行 → 割当 → 消化 → 締め）に従う（{@link #cancelSingleOnce}）。</p>
     *
     * <p>CMP-261125-2115: 実行時の割当解除（{@link ShiftBudgetCancelReason#USER_UNASSIGNED}）から、割当解除の TX の
     * コミット後に呼ばれる。監査ログと閾値の再評価は呼び出し側（{@code ShiftBudgetAssignmentRemovalService}）が、
     * 返す結果の組織・割当で行う。</p>
     *
     * @return 実際に取り消した件数と、その組織・割当（取り消すものが無ければ {@link CancellationResult#empty()}）
     */
    public CancellationResult cancelSingleConsumption(Long slotId, Long userId, ShiftBudgetCancelReason reason) {
        return runSingleCancel(slotId, userId, reason, false);
    }

    /**
     * 整合バッチ用: 単一 (slot, user) の PLANNED 消化を、<b>いまも割当 JSON にいない</b>ときだけ取り消す
     * （CMP-261125-2115 検分差し戻し 重大 1。取りこぼしの最終的な受け皿）。
     *
     * <p>スケジュール行の次に枠の行を共有ロックして割当 JSON を読む（{@link ShiftBudgetConsumptionRepository#lockSlotAssignmentOfUser}）。
     * 実行時の割当操作は枠の行を更新するので、この TX がコミットするまで同じ人を戻せない。ロック読み取りは最新の
     * コミットを読むので、検出の後に戻された人の消化は取り消さない。ロックは「親（スケジュール）→ 枠」の順で取り、
     * 割当操作の「親 → 枠」の順と循環しない。枠が無い・論理削除済みなら何もしない
     * （枠の削除側・既存の孤児整合 {@link #cancelAllForShift(Long, long)} の対象）。</p>
     *
     * @return 実際に取り消した件数と、その組織・割当
     */
    public CancellationResult cancelPlannedIfStillUnassigned(Long slotId, Long userId, ShiftBudgetCancelReason reason) {
        return runSingleCancel(slotId, userId, reason, true);
    }

    /** 単一 (slot, user) の取消の本体。ロック集合の不一致は最大 {@value #MAX_LOCK_ATTEMPTS} 回やり直し、尽きたら例外。 */
    private CancellationResult runSingleCancel(Long slotId, Long userId, ShiftBudgetCancelReason reason,
                                               boolean requireUnassigned) {
        ShiftBudgetLockSetChangedException last = null;
        for (int attempt = 1; attempt <= MAX_LOCK_ATTEMPTS; attempt++) {
            try {
                return requiresNewTx.execute(status -> cancelSingleOnce(slotId, userId, reason, requireUnassigned));
            } catch (ShiftBudgetLockSetChangedException e) {
                last = e;
            }
        }
        throw last;
    }

    /**
     * 単一 (slot, user) の取消を1回試みる（{@link #cancelOnce} の (slot, user) 版）。
     *
     * <ol>
     *   <li>発見（通常 SELECT）: PLANNED 行から親のスケジュールを知る。無ければ何もしない</li>
     *   <li>スケジュール行を FOR UPDATE（記録・公開遷移・締めと直列化。親が無くても取消は続ける）</li>
     *   <li>整合バッチのときは枠の行を FOR SHARE で読み、いまも割当にいれば何もしない</li>
     *   <li>割当を ID 昇順で FOR UPDATE → 消化を FOR UPDATE（発見後に割当の集合が変わればやり直し）</li>
     *   <li>印付き行は締めイベントを FOR UPDATE し、PREPARED なら遅延行へ回す。それ以外を割当 ID → 消化 ID の順で claim</li>
     * </ol>
     */
    private CancellationResult cancelSingleOnce(Long slotId, Long userId, ShiftBudgetCancelReason reason,
                                                boolean requireUnassigned) {
        java.util.Optional<ShiftBudgetConsumptionEntity> found = consumptionRepository
                .findBySlotIdAndUserIdAndStatusAndDeletedAtIsNull(slotId, userId, ShiftBudgetConsumptionStatus.PLANNED);
        if (found.isEmpty()) {
            return CancellationResult.empty();
        }
        Long shiftId = found.get().getShiftId();
        publicationPort.lockPublication(shiftId);
        if (requireUnassigned) {
            List<Long> assigned = consumptionRepository.lockSlotAssignmentOfUser(slotId, userId);
            if (assigned.isEmpty() || assigned.get(0) == null || assigned.get(0) != 0L) {
                return CancellationResult.empty();
            }
        }

        Set<Long> lockSet = new TreeSet<>(consumptionRepository.findLiveAllocationIdsBySlotAndUser(slotId, userId));
        Map<Long, ShiftBudgetAllocationEntity> locked = new java.util.HashMap<>();
        for (Long id : lockSet) {
            allocationRepository.findByIdForUpdate(id).ifPresent(a -> locked.put(a.getId(), a));
        }
        List<ShiftBudgetConsumptionEntity> rows = new ArrayList<>(consumptionRepository.lockLiveBySlotAndUser(slotId, userId));
        for (ShiftBudgetConsumptionEntity row : rows) {
            if (!lockSet.contains(row.getAllocationId())) {
                throw new ShiftBudgetLockSetChangedException("発見後に割当の集合が変わりました: slot=" + slotId
                        + ", user=" + userId + ", allocId=" + row.getAllocationId());
            }
        }
        rows.sort(Comparator.comparing(ShiftBudgetConsumptionEntity::getAllocationId)
                .thenComparing(ShiftBudgetConsumptionEntity::getId));

        int cancelled = 0;
        Map<Long, Long> countsByOrganization = new java.util.LinkedHashMap<>();
        Map<Long, Long> organizationsByAllocation = new java.util.LinkedHashMap<>();
        for (ShiftBudgetConsumptionEntity row : rows) {
            if (row.getStatus() != ShiftBudgetConsumptionStatus.PLANNED) {
                continue;
            }
            if (row.getCloseEventId() != null) {
                ShiftBudgetMonthlyCloseEventEntity marked = eventRepository.findByIdForUpdate(row.getCloseEventId()).orElse(null);
                if (marked != null && marked.getState() == ShiftBudgetCloseEventState.PREPARED) {
                    defer(row.getShiftId(), marked.getId());
                    continue;
                }
            }
            if (!claimCancel(row.getId(), row.getAllocationId(), row.getAmount(), reason)) {
                continue;
            }
            ShiftBudgetAllocationEntity allocation = locked.get(row.getAllocationId());
            Long organizationId = allocation == null ? null : allocation.getOrganizationId();
            cancelled++;
            countsByOrganization.merge(organizationId, 1L, Long::sum);
            organizationsByAllocation.put(row.getAllocationId(), organizationId);
        }
        return new CancellationResult(cancelled, countsByOrganization, organizationsByAllocation);
    }
}
