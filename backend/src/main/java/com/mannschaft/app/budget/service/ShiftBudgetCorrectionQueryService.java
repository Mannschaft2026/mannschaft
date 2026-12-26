package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.ShiftBudgetJournalSources;
import com.mannschaft.app.budget.dto.ShiftBudgetCloseView;
import com.mannschaft.app.budget.dto.ShiftBudgetAddedSlotUsers;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand.Snapshot;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionDelta;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionHistoryView;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionOverlay;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionView;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseRecordEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetMonthlyCloseCorrectionRepository;
import com.mannschaft.app.budget.repository.BudgetMonthlyCloseRecordRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import com.mannschaft.app.common.paging.PageRequests;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * CMP-260909-2152 月次締め後訂正の読取（budget ドメインの読取 TX）。
 *
 * <p>reader（割当一覧・詳細・更新結果・summary・個人別・時給別）が「訂正後の値」を出すための値と、
 * 履歴画面の締め事実・訂正履歴を返す。割当数・訂正件数に依らずクエリ数が一定になるよう、
 * 集計は割当IDのまとめ引き、明細は「各明細の最新の訂正行」だけを読む。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftBudgetCorrectionQueryService {

    static final int MAX_PAGE_SIZE = 100;

    private final BudgetTransactionRepository transactionRepository;
    private final BudgetMonthlyCloseRecordRepository recordRepository;
    private final BudgetMonthlyCloseCorrectionRepository correctionRepository;

    /** 割当ごとの訂正差額合計（仕訳ベース＝丸め済み）。訂正の無い割当は含めない（呼出側は 0 と扱う）。割当数に依らず1クエリ。 */
    public Map<Long, BigDecimal> correctionDeltaTotals(Collection<Long> allocationIds) {
        Map<Long, BigDecimal> totals = new HashMap<>();
        correctionDeltas(allocationIds).forEach((id, d) -> totals.put(id, d.posted()));
        return totals;
    }

    /**
     * 割当ごとの訂正の版（締め記録の訂正番号の合計）。締め記録の無い割当は含めない（呼出側の照合では「無い」同士で一致）。
     * 割当数に依らず1クエリ（空なら0クエリ）。shiftbudget の {@code ShiftBudgetCorrectionConsistentRead} が、訂正の値と
     * 基準額を読んだ前後で照合する（Codex r8 P1／r9 P2）。
     */
    public Map<Long, Long> correctionVersions(Collection<Long> allocationIds) {
        if (allocationIds == null || allocationIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> versions = new HashMap<>();
        for (Object[] row : recordRepository.sumRevisionByAllocationIds(allocationIds)) {
            versions.put((Long) row[0], ((Number) row[1]).longValue());
        }
        return versions;
    }

    /**
     * 割当ごとの訂正差額（仕訳ベースと丸め前の両方）。訂正の無い割当は含めない（呼出側は
     * {@link ShiftBudgetCorrectionDelta#ZERO} と扱う）。割当数に依らず1クエリ。
     */
    public Map<Long, ShiftBudgetCorrectionDelta> correctionDeltas(Collection<Long> allocationIds) {
        if (allocationIds == null || allocationIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, ShiftBudgetCorrectionDelta> totals = new HashMap<>();
        for (Object[] row : recordRepository.sumCorrectionDeltaByAllocationIds(allocationIds)) {
            totals.put((Long) row[0], new ShiftBudgetCorrectionDelta((BigDecimal) row[1], (BigDecimal) row[2]));
        }
        return totals;
    }

    /**
     * 未計上の勤務の候補から除く「生存する締め後追加（ADD）の勤務枠×人」と、対象の締め期間の現在の訂正番号（ADD の
     * expected_revision）。追加明細は候補の勤務枠について<b>割当・締め期間を問わず</b>集める（勤務枠の日付が別の締め期間・
     * 別の割当の期間へ移った追加済みの勤務を、移動先の締めの候補に再び出して二重計上させないため。Codex r3 P1-B。
     * 重複検査 {@code ShiftBudgetCorrectionCommandService} と同じ範囲）。締め記録がまだ無い期間の番号は 0。
     * 勤務枠数・明細数に依らず2クエリ。
     */
    public ShiftBudgetAddedSlotUsers addedSlotUsers(Long allocationId, String targetMonth, Collection<Long> slotIds) {
        long revision = recordRepository.findByAllocationId(allocationId).stream()
                .filter(r -> targetMonth.equals(r.getTargetMonth()))
                .mapToLong(BudgetMonthlyCloseRecordEntity::getRevision).findFirst().orElse(0L);
        return new ShiftBudgetAddedSlotUsers(revision, List.copyOf(liveAddedSlotUsers(slotIds)));
    }

    /**
     * 指定の元の確定明細（消化行ID）のうち、最新の訂正で取り消されている（集計に入らない）もの。未計上勤務の一覧が、
     * 締め済みの原明細を取り消した勤務枠×人を再び候補に出すために使う（Codex r6 P1）。生死の判定は ADD の重複検査
     * （{@code ShiftBudgetCorrectionCommandService#requireNoLiveDuplicate}）と同じ規則（訂正が無ければ生存、あれば最新の
     * 訂正後の状態）。明細数に依らず1クエリ。
     */
    @Transactional(readOnly = true)
    public Set<Long> cancelledOriginals(Collection<Long> consumptionIds) {
        if (consumptionIds == null || consumptionIds.isEmpty()) {
            return Set.of();
        }
        return cancelledOf(consumptionIds, correctionRepository.findAllByConsumptionIds(consumptionIds));
    }

    /**
     * 勤務枠×人の元の確定明細のうち、最新の訂正で取り消されているものの消化行ID（Codex r7 P1）。公開・再公開の予定記録
     * （shiftbudget の記録 TX）が、勤務枠の行ロックを取った後に呼ぶ。取り消し済みの原明細は計上済みとみなさず、勤務枠が
     * 未締めの期間へ移っていれば移動先で予定を記録する（訂正は原明細を書き換えないため、元の CONFIRMED 行は残る）。
     * 判定は未計上一覧（{@link #cancelledOriginals}）・ADD の重複検査と同じ規則（3か所で同じ関数を使う）。
     *
     * <p>{@link #liveAddedSlotUsersLocked} と同じく、呼出側の記録 TX に参加し、ロック待ちの間に確定した訂正まで読むため
     * 共有ロック付きで読む（書込みはしない）。訂正行は勤務枠の後・割当と消化行より前に取る。</p>
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public Set<Long> cancelledOriginalsOfSlotUserLocked(Long slotId, Long userId) {
        if (slotId == null || userId == null) {
            return Set.of();
        }
        List<BudgetMonthlyCloseCorrectionEntity> rows = correctionRepository.findOriginalsBySlotUserForShare(slotId, userId);
        Set<Long> ids = new HashSet<>();
        for (BudgetMonthlyCloseCorrectionEntity c : rows) {
            ids.add(c.getConsumptionId());
        }
        return cancelledOf(ids, rows);
    }

    /** 訂正行から、各元の確定明細の最新の訂正で取り消されているものを選ぶ（ADD の重複検査と同じ生死の規則）。 */
    private static Set<Long> cancelledOf(Collection<Long> consumptionIds, List<BudgetMonthlyCloseCorrectionEntity> rows) {
        Map<Long, BudgetMonthlyCloseCorrectionEntity> latest = ShiftBudgetCorrectionCommandService.latestOriginals(rows);
        Set<Long> cancelled = new HashSet<>();
        for (Long consumptionId : consumptionIds) {
            if (!ShiftBudgetCorrectionCommandService.originalLive(latest.get(consumptionId))) {
                cancelled.add(consumptionId);
            }
        }
        return cancelled;
    }

    /**
     * 指定の勤務枠のうち、生存する締め後追加（ADD）がある勤務枠×人（割当・締め期間を問わない）。公開・再公開の記録が、
     * 締め後に追加済みの勤務を移動先の未締め期間で予定（PLANNED）として二重に計上しないために使う（Codex r2 P1-2）。
     * 勤務枠数に依らず1クエリ。
     */
    public Set<ShiftBudgetAddedSlotUsers.SlotUser> liveAddedSlotUsers(Collection<Long> slotIds) {
        if (slotIds == null || slotIds.isEmpty()) {
            return Set.of();
        }
        Set<ShiftBudgetAddedSlotUsers.SlotUser> live = new HashSet<>();
        for (BudgetMonthlyCloseCorrectionEntity c : correctionRepository.findLatestAddedBySlotIds(slotIds)) {
            if (c.isAfterLive()) {
                live.add(new ShiftBudgetAddedSlotUsers.SlotUser(c.getSlotId(), c.getUserId()));
            }
        }
        return live;
    }

    /**
     * {@link #liveAddedSlotUsers} の、呼出側の TX に参加して最新のコミット済み行を共有ロック付きで読む版（Codex r3 P1-C）。
     *
     * <p>公開・再公開の予定記録（shiftbudget の記録 TX）が、勤務枠の行ロック（締め後追加・取消の取消と共有する直列化点）を
     * 取った後に呼ぶ。記録 TX の REPEATABLE READ のスナップショットではなく、ロック待ちの間に確定した追加・復活まで読むため、
     * ロック付き読み取りにする（副問合せはロック付き読み取りでもスナップショットを読むので、各明細の最新は revision で選ぶ）。
     * 書込みはしない。呼出側の記録 TX に参加する（{@link Propagation#REQUIRED}。読み取り専用にしない＝参加先の書込み TX の
     * 中でロック付き読み取りをするため）。ドメインをまたぐ {@code MANDATORY} 呼び出しは D-3P-1 で禁じられているため使わない。</p>
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public Set<ShiftBudgetAddedSlotUsers.SlotUser> liveAddedSlotUsersLocked(Collection<Long> slotIds) {
        if (slotIds == null || slotIds.isEmpty()) {
            return Set.of();
        }
        Map<UUID, BudgetMonthlyCloseCorrectionEntity> latest = new HashMap<>();
        for (BudgetMonthlyCloseCorrectionEntity c : correctionRepository.findAddedBySlotIdsForShare(slotIds)) {
            latest.merge(c.getAddedLineId(), c, (a, b) -> a.getRevision() >= b.getRevision() ? a : b);
        }
        Set<ShiftBudgetAddedSlotUsers.SlotUser> live = new HashSet<>();
        for (BudgetMonthlyCloseCorrectionEntity c : latest.values()) {
            if (c.isAfterLive()) {
                live.add(new ShiftBudgetAddedSlotUsers.SlotUser(c.getSlotId(), c.getUserId()));
            }
        }
        return live;
    }

    /**
     * 指定の勤務枠群の締め後訂正の状態（Codex r10 P2）: 最新の訂正で取り消された元の確定明細と、生存する締め後追加（ADD）。
     * 公開失効・担当外の整合取消（shiftbudget の取消 TX）が、取り消し済みの原明細を締め後の取消の対象から外し、
     * ADD だけで計上した勤務を対象に加えるために使う。生死の判定は ADD の重複検査・未計上一覧・予定記録と同じ規則
     * （{@link ShiftBudgetCorrectionCommandService#latestOriginals}・{@link ShiftBudgetCorrectionCommandService#originalLive}、
     * ADD は追加明細ごとの最新の訂正後が生存か）。
     *
     * <p>{@link #liveAddedSlotUsersLocked} と同じく、呼出側の取消 TX に参加し、共有ロック付きで最新のコミット済み行を読む
     * （書込みはしない）。呼出側はスケジュールの行ロックの後・割当と消化行のロックより前に呼ぶ（訂正の書込み TX は
     * 訂正行の後に消化行を読むので、逆順に取ると行き違いになる）。勤務枠数・訂正件数に依らず3クエリ。</p>
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState correctionStateOfSlotsLocked(Collection<Long> slotIds) {
        if (slotIds == null || slotIds.isEmpty()) {
            return com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.EMPTY;
        }
        List<BudgetMonthlyCloseCorrectionEntity> originals = correctionRepository.findOriginalsBySlotIdsForShare(slotIds);
        Set<Long> originalIds = new HashSet<>();
        for (BudgetMonthlyCloseCorrectionEntity c : originals) {
            originalIds.add(c.getConsumptionId());
        }
        Set<Long> cancelled = cancelledOf(originalIds, originals);
        Map<UUID, BudgetMonthlyCloseCorrectionEntity> latestAdded = new HashMap<>();
        for (BudgetMonthlyCloseCorrectionEntity c : correctionRepository.findAddedBySlotIdsForShare(slotIds)) {
            latestAdded.merge(c.getAddedLineId(), c, (a, b) -> a.getRevision() >= b.getRevision() ? a : b);
        }
        List<BudgetMonthlyCloseCorrectionEntity> liveAdded = latestAdded.values().stream()
                .filter(BudgetMonthlyCloseCorrectionEntity::isAfterLive).toList();
        Map<UUID, Long> allocationOfRecord = new HashMap<>();
        if (!liveAdded.isEmpty()) {
            for (BudgetMonthlyCloseRecordEntity r : recordRepository.findAllById(
                    liveAdded.stream().map(BudgetMonthlyCloseCorrectionEntity::getCloseRecordId).distinct().toList())) {
                allocationOfRecord.put(r.getId(), r.getAllocationId());
            }
        }
        List<com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.LiveAdd> adds = new ArrayList<>();
        for (BudgetMonthlyCloseCorrectionEntity c : liveAdded) {
            adds.add(new com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.LiveAdd(c.getSlotId(), c.getUserId(), allocationOfRecord.get(c.getCloseRecordId())));
        }
        adds.sort(java.util.Comparator.comparing(com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.LiveAdd::slotId).thenComparing(com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState.LiveAdd::userId));
        return new com.mannschaft.app.budget.dto.ShiftBudgetSlotCorrectionState(cancelled, adds);
    }

    /** 割当ひとつぶんの訂正の重ね合わせ（訂正された元の明細の現在値・追加明細・差額合計）。 */
    public ShiftBudgetCorrectionOverlay overlay(Long allocationId) {
        List<BudgetMonthlyCloseRecordEntity> records = recordRepository.findByAllocationId(allocationId);
        if (records.isEmpty()) {
            return ShiftBudgetCorrectionOverlay.EMPTY;
        }
        BigDecimal delta = records.stream().map(r -> r.getPostedTotal().subtract(r.getOriginalAmount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal exactDelta = records.stream().map(r -> r.getExactTotal().subtract(r.getOriginalExactTotal()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<Long, ShiftBudgetCorrectionOverlay.Line> corrected = new HashMap<>();
        List<ShiftBudgetCorrectionOverlay.AddedLine> added = new ArrayList<>();
        for (BudgetMonthlyCloseCorrectionEntity c : correctionRepository
                .findLatestPerLine(records.stream().map(BudgetMonthlyCloseRecordEntity::getId).toList())) {
            if (BudgetMonthlyCloseCorrectionEntity.LINE_ORIGINAL.equals(c.getLineKind())) {
                corrected.put(c.getConsumptionId(), new ShiftBudgetCorrectionOverlay.Line(c.isAfterLive(),
                        c.getAfterHours(), c.getAfterHourlyRate(), c.getAfterAmount()));
            } else {
                added.add(new ShiftBudgetCorrectionOverlay.AddedLine(c.getAddedLineId(), c.getUserId(), c.getSlotId(),
                        c.isAfterLive(), c.getAfterHours(), c.getAfterHourlyRate(), c.getAfterAmount(), c.getWorkDate()));
            }
        }
        return new ShiftBudgetCorrectionOverlay(delta, corrected, added, exactDelta);
    }

    /** 割当が締めた月（旧締めの締めイベント補完用）。 */
    public record ClosedMonth(String month, java.time.Instant closedAt) {
    }

    /** 月次締め仕訳がある月の一覧（月次締めの原仕訳の日付の月と、仕訳の作成日時）。 */
    public List<ClosedMonth> closedMonths(Long allocationId) {
        return transactionRepository.findBySourceTypeAndSourceId(ShiftBudgetJournalSources.MONTHLY, allocationId)
                .stream()
                .map(t -> new ClosedMonth(java.time.YearMonth.from(t.getTransactionDate()).toString(),
                        t.getCreatedAt().atZone(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()))
                .toList();
    }

    /** 締め後訂正の現在の通し番号（締め記録が無ければ 0）。ADD の expected_revision に使う。 */
    public long currentRevision(Long allocationId, LocalDate monthEnd) {
        return transactionRepository.findBySourceTypeAndSourceIdAndTransactionDate(
                        ShiftBudgetJournalSources.MONTHLY, allocationId, monthEnd).stream()
                .findFirst()
                .flatMap(t -> recordRepository.findByOriginalTransactionId(t.getId()))
                .map(BudgetMonthlyCloseRecordEntity::getRevision)
                .orElse(0L);
    }

    /** 対象月の月次締め仕訳があるか。 */
    public boolean closeExists(Long allocationId, LocalDate monthEnd) {
        return !transactionRepository.findBySourceTypeAndSourceIdAndTransactionDate(
                ShiftBudgetJournalSources.MONTHLY, allocationId, monthEnd).isEmpty();
    }

    /**
     * 締めが訂正できる状態か（訂正の登録・履歴・未計上一覧で同じ判定。Codex r5 P2／r9 P1）。月次締め仕訳が無ければ 404、
     * 複数あれば 409、訂正できなければ 409 {@code BUDGET_033}。
     *
     * @param journalDate 原月次仕訳の日付（締めイベントが持つ）
     */
    public void requireCorrectable(Long allocationId, LocalDate journalDate, Snapshot facts) {
        List<BudgetTransactionEntity> journals = transactionRepository.findBySourceTypeAndSourceIdAndTransactionDate(
                ShiftBudgetJournalSources.MONTHLY, allocationId, journalDate);
        if (journals.isEmpty()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        if (journals.size() > 1) {
            throw new BusinessException(BudgetErrorCode.BUDGET_025);
        }
        BudgetTransactionEntity journal = journals.get(0);
        requireCorrectable(journal, recordRepository.findByOriginalTransactionId(journal.getId()), facts);
    }

    /**
     * 訂正できない締め: ① 汎用取消の禁止より前に反転された月次締め仕訳（生存する反転仕訳がある。収支は 0 で、訂正後の月合計と
     * 食い違う。Codex r9 P1）、② 締め記録がまだ無く（訂正前）、明細集合を特定できない（確定明細の合計が原仕訳と合わない・
     * 印の無い旧締めが同じ割当に複数ある。Codex r5 P2）。
     */
    private void requireCorrectable(BudgetTransactionEntity journal, Optional<BudgetMonthlyCloseRecordEntity> record,
                                    Snapshot facts) {
        if (transactionRepository.existsByReversalOfId(journal.getId())) {
            throw new BusinessException(BudgetErrorCode.BUDGET_033);
        }
        if (record.isEmpty() && !facts.matchesJournal(journal.getAmount())) {
            throw new BusinessException(BudgetErrorCode.BUDGET_033);
        }
    }

    /**
     * 締め事実と訂正履歴（revision 昇順）。締め記録がまだ無い月（訂正前）は、原仕訳と shiftbudget の値から
     * 「締めた事実」を合成して返す（履歴は空）。月次締め仕訳が無ければ 404、複数あれば 409。
     *
     * @param includePay 明細ごとの勤務時間・時給・金額・差額・行ごとの増減額・対応する仕訳の番号を含めるか（組織 BUDGET_ADMIN の閲覧者だけ true。
     *                   false なら {@link ShiftBudgetCorrectionView#withoutPay()} で外す）
     */
    public ShiftBudgetCorrectionHistoryView history(Long allocationId, String targetMonth, LocalDate monthEnd,
                                                    int page, int size, Snapshot facts, boolean includePay) {
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        List<BudgetTransactionEntity> journals = transactionRepository.findBySourceTypeAndSourceIdAndTransactionDate(
                ShiftBudgetJournalSources.MONTHLY, allocationId, monthEnd);
        if (journals.isEmpty()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        if (journals.size() > 1) {
            throw new BusinessException(BudgetErrorCode.BUDGET_025);
        }
        BudgetTransactionEntity journal = journals.get(0);
        Optional<BudgetMonthlyCloseRecordEntity> found = recordRepository.findByOriginalTransactionId(journal.getId());
        requireCorrectable(journal, found, facts);
        if (found.isEmpty()) {
            return new ShiftBudgetCorrectionHistoryView(new ShiftBudgetCloseView(journal.getAmount(),
                    facts.lines().size(), facts.closedAt() != null ? facts.closedAt()
                            : journal.getCreatedAt().atZone(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(),
                    facts.closeActorKind() != null ? facts.closeActorKind() : "UNKNOWN",
                    "MANUAL".equals(facts.closeActorKind()) ? facts.closeActorUserId() : null, 0L,
                    journal.getAmount(), 0, BigDecimal.ZERO, BigDecimal.ZERO),
                    List.of(), safePage, safeSize, 0L);
        }
        BudgetMonthlyCloseRecordEntity record = found.get();
        int addedCount = 0;
        BigDecimal addedAmount = BigDecimal.ZERO;
        for (BudgetMonthlyCloseCorrectionEntity c : correctionRepository.findLatestPerLine(List.of(record.getId()))) {
            if (BudgetMonthlyCloseCorrectionEntity.LINE_ADDED.equals(c.getLineKind()) && c.isAfterLive()) {
                addedCount++;
                addedAmount = addedAmount.add(c.getAfterAmount());
            }
        }
        Page<BudgetMonthlyCloseCorrectionEntity> items = correctionRepository
                .findByCloseRecordIdOrderByRevisionAscIdAsc(record.getId(), PageRequests.of(safePage, safeSize, MAX_PAGE_SIZE));
        ShiftBudgetCloseView close = new ShiftBudgetCloseView(record.getOriginalAmount(), record.getOriginalLineCount(),
                record.getClosedAt(), record.getCloseActorKind(), record.getCloseActorUserId(), record.getRevision(),
                record.getPostedTotal(), addedCount, addedAmount.setScale(2, java.math.RoundingMode.HALF_UP),
                record.getPostedTotal().subtract(record.getOriginalAmount()));
        return new ShiftBudgetCorrectionHistoryView(close,
                items.getContent().stream().map(ShiftBudgetCorrectionView::from)
                        .map(v -> includePay ? v : v.withoutPay()).toList(),
                safePage, safeSize, items.getTotalElements());
    }
}
