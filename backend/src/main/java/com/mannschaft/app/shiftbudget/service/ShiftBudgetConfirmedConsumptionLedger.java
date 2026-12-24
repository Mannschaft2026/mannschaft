package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventOrigin;
import com.mannschaft.app.shiftbudget.ShiftBudgetCloseEventState;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionItem;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionListResponse;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetMonthlyCloseEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * CMP-260910-1558: 確定済み消化の一覧と解除（shiftbudget ドメインの帳簿だけを読み書きする部分）。
 *
 * <p>権限・機能フラグの判定と監査ログは呼び出し側の {@link ShiftBudgetConfirmedConsumptionService} が
 * トランザクションの外で行う。本クラスのトランザクションは自ドメインの表（と、計上額の read-only 参照）に
 * 閉じる（番人 D-3T: トランザクションの入口から他ドメインの Repository へ到達しない）。</p>
 *
 * <h2>解除の条件（会計未計上に限る）</h2>
 * <p>解除できるのは「確定済み消化があるのに、会計へは何も計上されていない」割当だけである。
 * これは CMP-260910-1556 の月次締め部分適用が残した姿（消化は CONFIRMED・月次仕訳は無いか 0 円）そのもので、
 * 確定を取り消しても会計との食い違いは生じない。月次仕訳に金額が立っている割当の確定を取り消すと
 * 仕訳と消化の帳簿が食い違うため {@link ShiftBudgetErrorCode#CONFIRMED_CONSUMPTIONS_POSTED} で拒否する。
 * 締め期間（CMP-260909-2152）の導入後は 1 つの割当が複数の期間に跨り月次仕訳を複数持ちうるが、判定は生存する月次仕訳の
 * <b>合計</b>で行うので、どれか 1 件でも金額が立っていれば拒否する（「一部の期間だけ計上済み」でも解除しない）。</p>
 *
 * <h2>締め済み期間は不変（CMP-260909-2152 との統合）</h2>
 * <p>割当に締めイベント（PREPARED／CLOSED）が 1 件でもあれば、金額にかかわらず解除しない（同じく
 * {@link ShiftBudgetErrorCode#CONFIRMED_CONSUMPTIONS_POSTED}）。CLOSED のイベントは 0 円でも必ず月次仕訳を持ち
 * （旧締めの取り込み LEGACY_IMPORT を含む）、その期間の CONFIRMED は「締め済み期間は不変」の規則で取り消さない
 * （締め後の取消は訂正で扱う）。PREPARED は締めの途中で、解除と交差させない。締めイベントの残る割当は
 * 割当の削除も 409 {@code SHIFT_BUDGET_013} で拒否されるため（{@link ShiftBudgetAllocationService}）、解除しても後始末にならない。
 * 解除できるのは、旧締め（CMP-260910-1556 の部分適用）が消化だけを確定し、月次仕訳も締めイベントも残さなかった割当に限られる。</p>
 *
 * <h2>解除で何が変わるか</h2>
 * <ul>
 *   <li>対象の CONFIRMED 消化を CANCELLED（{@code MANUAL_REVERSE}）へ遷移させる。物理削除はしない（監査証跡）</li>
 *   <li>{@code consumed_amount} から解除した金額を差し引く（シフト取消の経路と同じ扱い）</li>
 *   <li>{@code confirmed_amount} を生存 CONFIRMED 消化の合計（解除後は 0）で上書きする。ずれていた集計列もここで正される</li>
 * </ul>
 * <p>月次締めと同じく割当行を排他ロックしてから判定・更新するため、締めと解除が交差しても二重に処理しない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetConfirmedConsumptionLedger {

    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetMonthlyCloseEventRepository closeEventRepository;

    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 割当の確定済み消化の一覧と、確定合計・会計計上額・解除可否を返す。
     * 別組織の割当は IDOR 対策で 404。
     */
    @Transactional(readOnly = true)
    public ConfirmedConsumptionListResponse list(Long organizationId, Long allocationId) {
        ShiftBudgetAllocationEntity allocation = findLiveOrThrow(organizationId, allocationId);
        List<ShiftBudgetConsumptionEntity> confirmed = liveConfirmed(allocation.getId());
        BigDecimal confirmedAmount = sum(confirmed);
        BigDecimal postedAmount = postedAmount(allocation.getId());
        return ConfirmedConsumptionListResponse.builder()
                .allocationId(allocation.getId())
                .confirmedCount(confirmed.size())
                .confirmedAmount(confirmedAmount)
                .postedAmount(postedAmount)
                .releasable(!confirmed.isEmpty() && postedAmount.signum() == 0
                        && allocationRepository.countLiveCloseEvents(allocation.getId()) == 0)
                .items(toItems(allocation.getId(), confirmed))
                .build();
    }

    /**
     * 会計未計上の確定済み消化をすべて解除する。
     *
     * @throws BusinessException 割当が無い・別組織（404）、確定済み消化が無い（409 035）、会計計上済み（409 034）
     */
    @Transactional
    public ReleaseResult release(Long organizationId, Long allocationId) {
        findLiveOrThrow(organizationId, allocationId);
        // 月次締め（closeOneAllocation）と同じ割当行ロックで直列化してから判定する。
        ShiftBudgetAllocationEntity allocation = allocationRepository.findByIdForUpdate(allocationId)
                .filter(a -> a.getDeletedAt() == null && organizationId.equals(a.getOrganizationId()))
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));

        List<ShiftBudgetConsumptionEntity> confirmed = liveConfirmed(allocation.getId());
        if (confirmed.isEmpty()) {
            throw new BusinessException(ShiftBudgetErrorCode.NO_CONFIRMED_CONSUMPTIONS);
        }
        if (postedAmount(allocation.getId()).signum() != 0) {
            throw new BusinessException(ShiftBudgetErrorCode.CONFIRMED_CONSUMPTIONS_POSTED);
        }
        // 締め済み期間は不変（CMP-260909-2152）。締めイベント（PREPARED／CLOSED）が残る割当は、割当行ロックの下で
        // ロック付き読取により確かめてから拒否する（0 円の月次仕訳しか無い締め済み期間も解除しない）。
        if (!allocationRepository.lockLiveCloseEventIds(allocation.getId()).isEmpty()) {
            throw new BusinessException(ShiftBudgetErrorCode.CONFIRMED_CONSUMPTIONS_POSTED);
        }

        List<Long> ids = confirmed.stream().map(ShiftBudgetConsumptionEntity::getId).toList();
        BigDecimal releasedAmount = sum(confirmed);
        int released = consumptionRepository.releaseConfirmedByIds(ids, LocalDateTime.now(wallClock));
        if (released != ids.size()) {
            // 割当行ロックの下で読んだ集合が更新時に変わっていた。部分的な解除を残さないよう全体を巻き戻す。
            throw new IllegalStateException(String.format(
                    "確定済み消化の解除件数が一致しません: allocationId=%d, expected=%d, actual=%d",
                    allocation.getId(), ids.size(), released));
        }
        if (releasedAmount.signum() > 0) {
            allocationRepository.decrementConsumedAmount(allocation.getId(), releasedAmount);
        }
        allocationRepository.overwriteConfirmedAmount(allocation.getId(), sum(liveConfirmed(allocation.getId())));

        log.info("F08.7 確定済み消化を解除しました: allocationId={}, count={}, amount={}",
                allocation.getId(), ids.size(), releasedAmount);
        return new ReleaseResult(allocation.getId(), allocation.getTeamId(), ids, releasedAmount);
    }

    /**
     * 明細に締め期間キーを付ける。締めイベントは割当単位で1回だけ読む（CMP-260909-2152）。
     *
     * <p>帰属の規則は {@link ShiftBudgetCorrectionSnapshotService} と同じ: 印（close_event_id）のある明細はその CLOSED の
     * 締め、印の無い旧明細は旧締めの取り込み（LEGACY_IMPORT）がちょうど1件ならその締め。0件・2件以上は特定できず null。
     * 期間の帰属だけを返し、訂正の可否（原仕訳との合計不一致など）は訂正側が判定する。</p>
     */
    private List<ConfirmedConsumptionItem> toItems(Long allocationId, List<ShiftBudgetConsumptionEntity> confirmed) {
        List<ShiftBudgetMonthlyCloseEventEntity> closed = closeEventRepository.findByAllocationIdAndState(
                allocationId, ShiftBudgetCloseEventState.CLOSED);
        Map<UUID, String> keyByEvent = closed.stream().collect(Collectors.toMap(
                ShiftBudgetMonthlyCloseEventEntity::getId, ShiftBudgetMonthlyCloseEventEntity::getTargetMonth));
        List<String> legacyKeys = closed.stream()
                .filter(e -> e.getOrigin() == ShiftBudgetCloseEventOrigin.LEGACY_IMPORT)
                .map(ShiftBudgetMonthlyCloseEventEntity::getTargetMonth)
                .toList();
        String legacyKey = legacyKeys.size() == 1 ? legacyKeys.get(0) : null;
        Function<ShiftBudgetConsumptionEntity, String> periodKey = c -> c.getCloseEventId() != null
                ? keyByEvent.get(c.getCloseEventId())
                : legacyKey;
        return confirmed.stream().map(c -> ConfirmedConsumptionItem.from(c, periodKey.apply(c))).toList();
    }

    private ShiftBudgetAllocationEntity findLiveOrThrow(Long organizationId, Long allocationId) {
        return allocationRepository.findByIdAndOrganizationIdAndDeletedAtIsNull(allocationId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));
    }

    private List<ShiftBudgetConsumptionEntity> liveConfirmed(Long allocationId) {
        return consumptionRepository.findByAllocationIdAndStatusAndDeletedAtIsNullOrderByIdAsc(
                allocationId, ShiftBudgetConsumptionStatus.CONFIRMED);
    }

    private BigDecimal postedAmount(Long allocationId) {
        BigDecimal posted = allocationRepository.sumLiveMonthlyJournalAmount(allocationId);
        return posted == null ? BigDecimal.ZERO : posted;
    }

    private static BigDecimal sum(List<ShiftBudgetConsumptionEntity> consumptions) {
        return consumptions.stream()
                .map(ShiftBudgetConsumptionEntity::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * 解除の結果。監査ログの記録に使う。
     *
     * @param allocationId     割当 ID
     * @param teamId           割当のチーム（組織全体の割当は null）
     * @param consumptionIds   解除した消化 ID（昇順）
     * @param releasedAmount   解除した金額の合計
     */
    public record ReleaseResult(Long allocationId, Long teamId, List<Long> consumptionIds,
                                BigDecimal releasedAmount) {
    }
}
