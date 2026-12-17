package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetApprovalStatus;
import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.BudgetFiscalYearStatus;
import com.mannschaft.app.budget.BudgetTransactionType;
import com.mannschaft.app.budget.ShiftBudgetJournalSources;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand.ClosedLine;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionOutcome;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionView;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseRecordEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetMonthlyCloseCorrectionRepository;
import com.mannschaft.app.budget.repository.BudgetMonthlyCloseRecordRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_ADD;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_CANCEL;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_MODIFY;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_REVERSAL;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.LINE_ADDED;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.LINE_ORIGINAL;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.STATUS_ABSENT;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.STATUS_CANCELLED;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.STATUS_CONFIRMED;

/**
 * CMP-260909-2152 月次締め後訂正の登録（budget ドメインの書込み TX）。
 *
 * <p>TX 規則: 本クラスは budget の Repository だけを使う。shiftbudget の値（締め時点の確定明細・締めイベント）は
 * 段取り役が読取 TX で取得し、{@link ShiftBudgetCorrectionCommand.Snapshot} として値で持ち込む。</p>
 *
 * <p>順序（デッドロックを避けるため年度行→原仕訳→締め記録の固定順）:</p>
 * <ol>
 *   <li>同じ command_id の保存済み結果があれば返す（内容違いは 409）</li>
 *   <li>年度行を {@code FOR UPDATE} で読み、OPEN でなければ BUDGET_004（年度クローズはこのロックを待つ）</li>
 *   <li>原月次仕訳を {@code FOR UPDATE}（生存0件は404、2件以上は409）</li>
 *   <li>ロック待ちの間に同 command が確定した場合に備えて再検索</li>
 *   <li>締め記録を取得（無ければ作成。確定明細の合計・件数を原仕訳と照合）</li>
 *   <li>expected_revision を照合</li>
 *   <li>明細の訂正前後・月合計の差額を計算し、差額仕訳と訂正行を INSERT</li>
 *   <li>締め記録の revision・訂正後合計を更新</li>
 * </ol>
 * <p>原仕訳・元の消化行は書き換えない。訂正は追記だけで、月合計は丸め前の合計（exact_total）を持ち回り、
 * 丸めた値の差額を仕訳にするため、訂正を重ねても丸め誤差が累積しない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetCorrectionCommandService {

    private static final int MAX_CONTENT_OR_REASON = 500;
    /** 追加する勤務は1日まで。既存の明細の訂正は消化行の hours の列幅（5,2）の上限まで。 */
    private static final BigDecimal MAX_ADD_HOURS = new BigDecimal("24");
    private static final BigDecimal MAX_LINE_HOURS = new BigDecimal("999.99");
    /** 時給の列幅（DECIMAL(10,2)）の上限。 */
    public static final BigDecimal MAX_HOURLY_RATE = new BigDecimal("99999999.99");
    /** 明細金額の列幅（DECIMAL(12,2)）の上限。 */
    public static final BigDecimal MAX_LINE_AMOUNT = new BigDecimal("9999999999.99");

    private final BudgetTransactionRepository transactionRepository;
    private final BudgetFiscalYearRepository fiscalYearRepository;
    private final BudgetMonthlyCloseRecordRepository recordRepository;
    private final BudgetMonthlyCloseCorrectionRepository correctionRepository;

    /** 明細1行の現在値。 */
    private record LineState(String lineKind, Long consumptionId, UUID addedLineId, Long userId, Long slotId,
                             Long shiftId, LocalDate workDate, BigDecimal hours, BigDecimal hourlyRate,
                             BigDecimal amount, String status) {
        boolean live() {
            return STATUS_CONFIRMED.equals(status);
        }

        /** 月合計に入る金額。 */
        BigDecimal effective() {
            return live() ? amount : BigDecimal.ZERO;
        }
    }

    /**
     * 訂正を1件登録する。
     *
     * @return 登録した訂正行。同 command の再送では保存済みの結果（{@code replayed=true}）
     */
    @Transactional
    public ShiftBudgetCorrectionOutcome record(ShiftBudgetCorrectionCommand cmd) {
        validate(cmd);
        String hash = requestHash(cmd);

        // 1
        Optional<BudgetMonthlyCloseCorrectionEntity> prior = correctionRepository.findByCommandId(cmd.commandId());
        if (prior.isPresent()) {
            return replay(prior.get(), hash);
        }

        // 2 年度行（年度クローズと直列化）
        BudgetTransactionEntity peek = requireSingle(transactionRepository
                .findBySourceTypeAndSourceIdAndTransactionDate(ShiftBudgetJournalSources.MONTHLY,
                        cmd.allocationId(), cmd.originalTransactionDate()));
        BudgetFiscalYearEntity fiscalYear = fiscalYearRepository.findByIdForUpdate(peek.getFiscalYearId())
                .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_001));
        if (fiscalYear.getStatus() != BudgetFiscalYearStatus.OPEN) {
            throw new BusinessException(BudgetErrorCode.BUDGET_004);
        }

        // 3 原月次仕訳
        BudgetTransactionEntity journal = requireSingle(transactionRepository
                .findBySourceForUpdate(ShiftBudgetJournalSources.MONTHLY, cmd.allocationId(),
                        cmd.originalTransactionDate()));

        // 4 ロック待ちの間に同 command が確定していないか（通常の SELECT は REPEATABLE READ のスナップショットを
        // 読むため、ロック付き読み取りで最新のコミット済み行を読む）
        prior = correctionRepository.findByCommandIdForUpdate(cmd.commandId());
        if (prior.isPresent()) {
            return replay(prior.get(), hash);
        }

        // 5 締め記録
        BudgetMonthlyCloseRecordEntity record = recordRepository
                .findByOriginalTransactionIdForUpdate(journal.getId())
                .orElseGet(() -> createRecord(cmd, journal));

        // 6 expected_revision
        if (cmd.expectedRevision() != record.getRevision()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_026);
        }

        // 7 訂正前後の明細と差額
        Transition t = transition(cmd, record);
        BigDecimal exactDelta = t.after().effective().subtract(t.before().effective()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal newExact = record.getExactTotal().add(exactDelta).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal newPosted = newExact.setScale(0, RoundingMode.HALF_UP);
        BigDecimal postedDelta = newPosted.subtract(record.getPostedTotal());

        Long journalId = null;
        if (postedDelta.signum() != 0) {
            journalId = transactionRepository.save(correctionJournal(cmd, journal, postedDelta, record.getRevision() + 1))
                    .getId();
        }
        BudgetMonthlyCloseCorrectionEntity saved = correctionRepository.save(BudgetMonthlyCloseCorrectionEntity.builder()
                // ADD 行は自身の ID が追加明細ID。以後の訂正はこの ID で明細を特定する。
                .id(KIND_ADD.equals(t.kind()) ? t.after().addedLineId() : null)
                .closeRecordId(record.getId())
                .revision(record.getRevision() + 1)
                .kind(t.kind())
                .lineKind(t.after().lineKind())
                .consumptionId(t.after().consumptionId())
                .addedLineId(t.after().addedLineId())
                .reversesCorrectionId(t.reverses())
                .userId(t.after().userId())
                .workDate(t.after().workDate())
                .slotId(t.after().slotId())
                .shiftId(t.after().shiftId())
                .beforeHours(t.before().hours())
                .beforeHourlyRate(t.before().hourlyRate())
                .beforeAmount(t.before().amount())
                .beforeLineStatus(t.before().status())
                .afterHours(t.after().hours())
                .afterHourlyRate(t.after().hourlyRate())
                .afterAmount(t.after().amount())
                .afterLineStatus(t.after().status())
                .exactDelta(exactDelta)
                .postedDelta(postedDelta)
                .exactMonthTotalAfter(newExact)
                .content(cmd.content())
                .reason(cmd.reason())
                .actorUserId(cmd.actorUserId())
                .commandId(cmd.commandId())
                .requestHash(hash)
                .budgetTransactionId(journalId)
                .build());

        // 8
        record.applyCorrection(record.getRevision() + 1, newExact, newPosted);
        recordRepository.save(record);

        log.info("シフト予算の締め後訂正を登録: allocId={}, month={}, kind={}, revision={}, postedDelta={}",
                cmd.allocationId(), cmd.targetMonth(), t.kind(), saved.getRevision(), postedDelta);
        return new ShiftBudgetCorrectionOutcome(ShiftBudgetCorrectionView.from(saved), false,
                newPosted.subtract(record.getOriginalAmount()));
    }

    /**
     * 同じ command の保存済みの結果（再送の判定）。段取り役が、勤務者の所属・勤務枠の日付など&lt;b&gt;後から変わりうる
     * 業務条件を検査する前&lt;/b&gt;に呼ぶ（登録後に勤務者が退会・勤務枠が移動しても、同じ要求の再送は1回目と同じ結果を返す）。
     * 内容が違えば 409（BUDGET_032）。未登録なら空。
     */
    @Transactional(readOnly = true)
    public Optional<ShiftBudgetCorrectionOutcome> findRecorded(ShiftBudgetCorrectionCommand cmd) {
        if (cmd.commandId() == null) {
            return Optional.empty();
        }
        return correctionRepository.findByCommandId(cmd.commandId()).map(prior -> replay(prior, requestHash(cmd)));
    }

    // ─────────────────────────── 訂正前後の明細 ───────────────────────────

    private record Transition(String kind, UUID reverses, LineState before, LineState after) {
    }

    private Transition transition(ShiftBudgetCorrectionCommand cmd, BudgetMonthlyCloseRecordEntity record) {
        switch (cmd.kind()) {
            case KIND_ADD -> {
                UUID lineId = UuidV7Holder.next();
                LineState before = new LineState(LINE_ADDED, null, lineId, cmd.userId(), cmd.slotId(), cmd.shiftId(),
                        cmd.workDate(), BigDecimal.ZERO.setScale(2), null, BigDecimal.ZERO.setScale(2), STATUS_ABSENT);
                BigDecimal hours = scale2(cmd.hours());
                BigDecimal rate = scale2(cmd.hourlyRate());
                LineState after = new LineState(LINE_ADDED, null, lineId, cmd.userId(), cmd.slotId(), cmd.shiftId(),
                        cmd.workDate(), hours, rate, amountOf(rate, hours), STATUS_CONFIRMED);
                requireNoLiveDuplicate(record, cmd, cmd.slotId(), cmd.userId(), null, lineId);
                return new Transition(KIND_ADD, null, before, after);
            }
            case KIND_MODIFY -> {
                LineState cur = currentState(record, cmd, cmd.lineKind(), cmd.consumptionId(), cmd.addedLineId());
                BigDecimal hours = scale2(cmd.hours());
                BigDecimal rate = scale2(cmd.hourlyRate());
                if (cur.live() && cur.hours().compareTo(hours) == 0
                        && cur.hourlyRate() != null && cur.hourlyRate().compareTo(rate) == 0) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_034);
                }
                if (!cur.live()) {
                    requireNoLiveDuplicate(record, cmd, cur.slotId(), cur.userId(), cur.consumptionId(), cur.addedLineId());
                }
                LineState after = withValues(cur, hours, rate, amountOf(rate, hours), STATUS_CONFIRMED);
                return new Transition(KIND_MODIFY, null, cur, after);
            }
            case KIND_CANCEL -> {
                LineState cur = currentState(record, cmd, cmd.lineKind(), cmd.consumptionId(), cmd.addedLineId());
                if (!cur.live()) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_034);
                }
                LineState after = withValues(cur, cur.hours(), cur.hourlyRate(), BigDecimal.ZERO.setScale(2),
                        STATUS_CANCELLED);
                return new Transition(KIND_CANCEL, null, cur, after);
            }
            case KIND_REVERSAL -> {
                BudgetMonthlyCloseCorrectionEntity target = correctionRepository
                        .findByIdAndCloseRecordId(cmd.reversesCorrectionId(), record.getId())
                        .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_028));
                BudgetMonthlyCloseCorrectionEntity latest = latestOf(record, target.getLineKind(),
                        target.getConsumptionId(), target.getAddedLineId());
                if (latest == null || !latest.getId().equals(target.getId())) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_029);
                }
                LineState cur = fromAfter(target);
                LineState after = new LineState(target.getLineKind(), target.getConsumptionId(), target.getAddedLineId(),
                        target.getUserId(), target.getSlotId(), target.getShiftId(), target.getWorkDate(),
                        target.getBeforeHours(), target.getBeforeHourlyRate(), target.getBeforeAmount(),
                        target.getBeforeLineStatus());
                if (!cur.live() && after.live()) {
                    requireNoLiveDuplicate(record, cmd, after.slotId(), after.userId(), after.consumptionId(),
                            after.addedLineId());
                }
                return new Transition(KIND_REVERSAL, target.getId(), cur, after);
            }
            default -> throw new BusinessException(BudgetErrorCode.BUDGET_035);
        }
    }

    private static LineState withValues(LineState base, BigDecimal hours, BigDecimal rate, BigDecimal amount,
                                        String status) {
        return new LineState(base.lineKind(), base.consumptionId(), base.addedLineId(), base.userId(), base.slotId(),
                base.shiftId(), base.workDate(), hours, rate, amount, status);
    }

    private static LineState fromAfter(BudgetMonthlyCloseCorrectionEntity c) {
        return new LineState(c.getLineKind(), c.getConsumptionId(), c.getAddedLineId(), c.getUserId(), c.getSlotId(),
                c.getShiftId(), c.getWorkDate(), c.getAfterHours(), c.getAfterHourlyRate(), c.getAfterAmount(),
                c.getAfterLineStatus());
    }

    /** 明細の現在値（最新の訂正の訂正後。訂正が無い元の明細は締めた時点の値）。無ければ 404。 */
    private LineState currentState(BudgetMonthlyCloseRecordEntity record, ShiftBudgetCorrectionCommand cmd,
                                   String lineKind, Long consumptionId, UUID addedLineId) {
        BudgetMonthlyCloseCorrectionEntity latest = latestOf(record, lineKind, consumptionId, addedLineId);
        if (latest != null) {
            return fromAfter(latest);
        }
        if (LINE_ORIGINAL.equals(lineKind) && consumptionId != null) {
            return cmd.snapshot().lines().stream()
                    .filter(l -> Objects.equals(l.consumptionId(), consumptionId))
                    .findFirst()
                    .map(ShiftBudgetCorrectionCommandService::fromClosedLine)
                    .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_027));
        }
        throw new BusinessException(BudgetErrorCode.BUDGET_027);
    }

    private static LineState fromClosedLine(ClosedLine l) {
        return new LineState(LINE_ORIGINAL, l.consumptionId(), null, l.userId(), l.slotId(), l.shiftId(), null,
                scale2(l.hours()), scale2(l.hourlyRate()), l.amount().setScale(2, RoundingMode.HALF_UP),
                STATUS_CONFIRMED);
    }

    private BudgetMonthlyCloseCorrectionEntity latestOf(BudgetMonthlyCloseRecordEntity record, String lineKind,
                                                        Long consumptionId, UUID addedLineId) {
        if (LINE_ORIGINAL.equals(lineKind) && consumptionId != null) {
            return correctionRepository.findFirstByCloseRecordIdAndConsumptionIdOrderByRevisionDesc(
                    record.getId(), consumptionId).orElse(null);
        }
        if (LINE_ADDED.equals(lineKind) && addedLineId != null) {
            return correctionRepository.findFirstByCloseRecordIdAndAddedLineIdOrderByRevisionDesc(
                    record.getId(), addedLineId).orElse(null);
        }
        return null;
    }

    /**
     * 非生存→生存になる操作（ADD・取消の取消・取消済み明細の訂正）の重複検査。
     * 同じ勤務枠・同じ人の実質生存明細と、予定（PLANNED）の消化が無いこと。実質生存明細は&lt;b&gt;割当内の全締め期間&lt;/b&gt;で見る
     * （この締めの元の明細、他の締めで確定した元の明細、どの締めの追加明細も。勤務枠の日付が別の締め期間へ移った後に
     * 同じ枠×人を別の締めへ追加して二重計上しないため）。各明細の生死は最新の訂正行で判定し、割当内の締め記録・
     * 明細数に依らず2クエリで読む。勤務枠の無い追加は検査しない。
     *
     * <p>締め記録と訂正行はロック付き読み取りで読む（Codex r2 P1-3）。この TX は年度行ロックより前の通常 SELECT で
     * REPEATABLE READ のスナップショットが決まっているため、通常 SELECT ではロック待ちの間に別の締め期間で確定した
     * 復活・追加が見えず、同じ枠×人を2つの締めで同時に生存させてしまう。</p>
     */
    private void requireNoLiveDuplicate(BudgetMonthlyCloseRecordEntity record, ShiftBudgetCorrectionCommand cmd,
                                        Long slotId, Long userId, Long selfConsumptionId, UUID selfAddedLineId) {
        if (slotId == null || userId == null) {
            return;
        }
        if (cmd.snapshot().plannedSlotUsers().contains(slotId + ":" + userId)) {
            throw new BusinessException(BudgetErrorCode.BUDGET_031);
        }
        List<UUID> recordIds = new ArrayList<>();
        recordIds.add(record.getId());
        for (BudgetMonthlyCloseRecordEntity r : recordRepository.findByAllocationIdForUpdate(cmd.allocationId())) {
            if (!recordIds.contains(r.getId())) {
                recordIds.add(r.getId());
            }
        }
        Map<Long, BudgetMonthlyCloseCorrectionEntity> latestOriginal = new HashMap<>();
        for (BudgetMonthlyCloseCorrectionEntity c : latestPerLine(
                correctionRepository.findAllByCloseRecordIdsForUpdate(recordIds))) {
            if (LINE_ORIGINAL.equals(c.getLineKind()) && c.getConsumptionId() != null) {
                latestOriginal.put(c.getConsumptionId(), c);
            } else if (LINE_ADDED.equals(c.getLineKind()) && c.isAfterLive()
                    && Objects.equals(c.getSlotId(), slotId) && Objects.equals(c.getUserId(), userId)
                    && !Objects.equals(c.getAddedLineId(), selfAddedLineId)) {
                throw new BusinessException(BudgetErrorCode.BUDGET_030);
            }
        }
        for (ClosedLine line : cmd.snapshot().lines()) {
            if (Objects.equals(line.slotId(), slotId) && Objects.equals(line.userId(), userId)
                    && !Objects.equals(line.consumptionId(), selfConsumptionId)
                    && originalLive(latestOriginal.get(line.consumptionId()))) {
                throw new BusinessException(BudgetErrorCode.BUDGET_030);
            }
        }
        Long otherClose = cmd.snapshot().otherCloseConfirmed().get(slotId + ":" + userId);
        if (otherClose != null && !otherClose.equals(selfConsumptionId)
                && originalLive(latestOriginal.get(otherClose))) {
            throw new BusinessException(BudgetErrorCode.BUDGET_030);
        }
    }

    /** 各明細（締め記録×元の消化行ID／追加明細ID）の最新 revision の訂正行。 */
    private static List<BudgetMonthlyCloseCorrectionEntity> latestPerLine(List<BudgetMonthlyCloseCorrectionEntity> rows) {
        Map<String, BudgetMonthlyCloseCorrectionEntity> latest = new HashMap<>();
        for (BudgetMonthlyCloseCorrectionEntity c : rows) {
            String line = c.getCloseRecordId() + ":" + (c.getConsumptionId() != null ? "O" + c.getConsumptionId()
                    : "A" + c.getAddedLineId());
            latest.merge(line, c, (a, b) -> a.getRevision() >= b.getRevision() ? a : b);
        }
        return List.copyOf(latest.values());
    }

    /** 元の確定明細が生存か（訂正が無ければ締めた時点のまま生存、あれば最新の訂正後の状態）。 */
    private static boolean originalLive(BudgetMonthlyCloseCorrectionEntity latest) {
        return latest == null || latest.isAfterLive();
    }

    // ─────────────────────────── 締め記録・仕訳 ───────────────────────────

    private BudgetMonthlyCloseRecordEntity createRecord(ShiftBudgetCorrectionCommand cmd,
                                                        BudgetTransactionEntity journal) {
        BigDecimal exact = cmd.snapshot().lines().stream().map(ClosedLine::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
        if (exact.setScale(0, RoundingMode.HALF_UP).compareTo(journal.getAmount()) != 0) {
            // 複数月を締めた割当など、確定明細の合計が原仕訳と合わないものは月を特定できない。誤った訂正を作らない。
            log.warn("締め後訂正: 確定明細の合計が原仕訳と一致しない: allocId={}, month={}, lines={}, journal={}",
                    cmd.allocationId(), cmd.targetMonth(), exact, journal.getAmount());
            throw new BusinessException(BudgetErrorCode.BUDGET_033);
        }
        Snapshot2 s = new Snapshot2(cmd);
        return recordRepository.save(BudgetMonthlyCloseRecordEntity.builder()
                .originalTransactionId(journal.getId())
                .allocationId(cmd.allocationId())
                .targetMonth(cmd.targetMonth())
                .originalAmount(journal.getAmount())
                .originalLineCount(cmd.snapshot().lines().size())
                .originalExactTotal(exact)
                .closeActorKind(s.kind())
                .closeActorUserId(s.userId())
                .originalRecordedBy(journal.getRecordedBy())
                .closedAt(cmd.snapshot().closedAt() != null ? cmd.snapshot().closedAt()
                        : journal.getCreatedAt().atZone(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant())
                .revision(0L)
                .postedTotal(journal.getAmount())
                .exactTotal(exact)
                .build());
    }

    /** 締めイベントが無い（旧締め）ときは UNKNOWN。割当作成者・仕訳記録者を操作者として出さない。 */
    private record Snapshot2(ShiftBudgetCorrectionCommand cmd) {
        String kind() {
            String k = cmd.snapshot().closeActorKind();
            return k == null ? "UNKNOWN" : k;
        }

        Long userId() {
            return "MANUAL".equals(kind()) ? cmd.snapshot().closeActorUserId() : null;
        }
    }

    private BudgetTransactionEntity correctionJournal(ShiftBudgetCorrectionCommand cmd, BudgetTransactionEntity original,
                                                      BigDecimal postedDelta, long revision) {
        YearMonth ym = YearMonth.parse(cmd.targetMonth());
        return BudgetTransactionEntity.builder()
                .fiscalYearId(original.getFiscalYearId())
                .categoryId(original.getCategoryId())
                .scopeType(original.getScopeType())
                .scopeId(original.getScopeId())
                .transactionType(BudgetTransactionType.EXPENSE)
                .amount(postedDelta)
                .transactionDate(original.getTransactionDate())
                .title(String.format("%d年%d月 シフト人件費（締め後訂正）", ym.getYear(), ym.getMonthValue()))
                .description("F08.7 月次締め後の訂正による差額仕訳（訂正 revision " + revision + "）")
                .isAutoRecorded(true)
                .sourceType(ShiftBudgetJournalSources.CORRECTION)
                .sourceId(cmd.allocationId())
                .approvalStatus(BudgetApprovalStatus.APPROVED)
                .recordedBy(cmd.actorUserId())
                .build();
    }

    private static BudgetTransactionEntity requireSingle(List<BudgetTransactionEntity> journals) {
        if (journals.isEmpty()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        if (journals.size() > 1) {
            throw new BusinessException(BudgetErrorCode.BUDGET_025);
        }
        return journals.get(0);
    }

    // ─────────────────────────── 冪等・入力 ───────────────────────────

    private ShiftBudgetCorrectionOutcome replay(BudgetMonthlyCloseCorrectionEntity prior, String hash) {
        if (!prior.getRequestHash().equals(hash)) {
            throw new BusinessException(BudgetErrorCode.BUDGET_032);
        }
        BigDecimal delta = recordRepository.findById(prior.getCloseRecordId())
                .map(r -> r.getPostedTotal().subtract(r.getOriginalAmount()))
                .orElse(BigDecimal.ZERO);
        return new ShiftBudgetCorrectionOutcome(ShiftBudgetCorrectionView.from(prior), true, delta);
    }

    private static void validate(ShiftBudgetCorrectionCommand cmd) {
        boolean bad = cmd.commandId() == null || cmd.allocationId() == null || cmd.kind() == null
                || cmd.reason() == null || cmd.reason().isBlank() || cmd.reason().length() > MAX_CONTENT_OR_REASON
                || (cmd.content() != null && cmd.content().length() > MAX_CONTENT_OR_REASON)
                || cmd.actorUserId() == null || cmd.snapshot() == null || cmd.originalTransactionDate() == null
                || cmd.expectedRevision() < 0;
        if (!bad && (KIND_MODIFY.equals(cmd.kind()) || KIND_ADD.equals(cmd.kind()))) {
            // 保存精度（小数2桁）に丸めた値で検証する（0.001 は丸めると 0 で、0 時間・0 円の明細を確定させてしまう）。
            // 時給・金額は列幅（DECIMAL(10,2)・DECIMAL(12,2)）に収まること。
            BigDecimal hours = scale2(cmd.hours());
            BigDecimal rate = scale2(cmd.hourlyRate());
            bad = hours == null || hours.signum() <= 0
                    || hours.compareTo(KIND_ADD.equals(cmd.kind()) ? MAX_ADD_HOURS : MAX_LINE_HOURS) > 0
                    || rate == null || rate.signum() < 0 || rate.compareTo(MAX_HOURLY_RATE) > 0
                    || amountOf(rate, hours).compareTo(MAX_LINE_AMOUNT) > 0
                    || (KIND_ADD.equals(cmd.kind()) && (rate.signum() <= 0 || cmd.userId() == null
                    || cmd.workDate() == null));
        }
        if (!bad && (KIND_MODIFY.equals(cmd.kind()) || KIND_CANCEL.equals(cmd.kind()))) {
            bad = !(LINE_ORIGINAL.equals(cmd.lineKind()) && cmd.consumptionId() != null)
                    && !(LINE_ADDED.equals(cmd.lineKind()) && cmd.addedLineId() != null);
        }
        if (!bad && KIND_REVERSAL.equals(cmd.kind())) {
            bad = cmd.reversesCorrectionId() == null;
        }
        if (bad) {
            throw new BusinessException(BudgetErrorCode.BUDGET_035);
        }
    }

    /**
     * 要求の内容のハッシュ（同じ command_id の内容違いを 409 にするため）。各項目を「null は N、値は S＋文字数＋:＋値」で
     * 連結する（区切り文字を含む任意の文字列でも、項目の境目と null／文字列 "null" の区別が一意に復元できる）。
     */
    static String requestHash(ShiftBudgetCorrectionCommand c) {
        StringBuilder canonical = new StringBuilder();
        for (Object v : new Object[] {c.allocationId(), c.targetMonth(), c.expectedRevision(), c.kind(), c.lineKind(),
                c.consumptionId(), c.addedLineId(), c.reversesCorrectionId(), c.userId(), c.workDate(), c.slotId(),
                c.shiftId(), plain(c.hours()), plain(c.hourlyRate()), c.content(), c.reason(), c.actorUserId()}) {
            if (v == null) {
                canonical.append('N');
            } else {
                String s = v.toString();
                canonical.append('S').append(s.length()).append(':').append(s);
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 が使えない", e);
        }
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }

    /** 消化の金額と同じ式・同じ丸め（時給 × 時間、小数2桁 HALF_UP）。 */
    private static BigDecimal amountOf(BigDecimal rate, BigDecimal hours) {
        return rate.multiply(hours).setScale(2, RoundingMode.HALF_UP);
    }

    /** UUIDv7 の採番（追加明細ID は ADD 行自身の ID と同じ値にする）。 */
    private static final class UuidV7Holder {
        static UUID next() {
            return com.mannschaft.app.common.UuidV7.generate();
        }
    }
}
