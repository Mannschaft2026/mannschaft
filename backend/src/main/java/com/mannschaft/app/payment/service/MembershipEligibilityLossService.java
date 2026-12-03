package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.EvaluationContext;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * 受益者が項目スコープの適格を失った会費契約を「今の請求期間の終わり」で期末解約する
 * （CMP-261203-1520・マスター裁定 2026-12-03）。
 *
 * <p>受益者が適格を失うとは、スコープの所属（退会・除名・unfollow）、会員区分（MEMBER→SUPPORTER で「会員のみ」ON）、
 * スコープの存続（チーム／組織の論理削除・チームのアーカイブ）のいずれかが失われること。判定は購入時と同じ
 * {@link PaymentBeneficiaryEligibilityGate}。支払い済みの期間はそのまま使え（Stripe の
 * {@code cancel_at_period_end}）、再加入は新規加入し直しになる。</p>
 *
 * <p>イベント（{@code MembershipEligibilityLossListener}）と日次整合バッチ
 * （{@link MembershipEligibilityReconcileBatchService}）の双方から呼ばれる。イベントは「再判定のきっかけ」にすぎず、
 * 取りこぼし（イベントの出ない経路・消失）は日次バッチが補う。</p>
 *
 * <p><b>{@code @Transactional} は付けない。</b>契約ごとの処理は {@link MembershipEligibilityLossRunner} が
 * 独立トランザクションへ分解する（1 件の失敗で他契約を巻き込まない・Stripe をロック保持中の tx に抱えない）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipEligibilityLossService {

    /** 日次バッチが 1 回に読む候補 ID の件数。 */
    static final int RECONCILE_PAGE_SIZE = 500;

    /** 全ゼロの UUID（キーセットページングの開始位置。UUIDv7 はこれより必ず大きい）。 */
    private static final UUID MIN_UUID = new UUID(0L, 0L);

    private final MembershipSubscriptionRepository membershipSubscriptionRepository;
    private final MembershipEligibilityLossRunner runner;
    private final WithdrawalStateQueryService withdrawalStateQueryService;

    /**
     * スコープ単位の再判定（削除・アーカイブ・設定切替のイベント）をその場（event-pool）で処理する件数の上限。
     * 超える大きなスコープは event-pool を長時間占有するため、リスナー側では処理せず日次バッチへ委ねる（S5）。
     */
    @Value("${mannschaft.payment.eligibility.scope-inline-limit:200}")
    private int scopeInlineLimit = 200;

    /**
     * 日次バッチが 1 回に評価する契約数の上限（S4）。超えた分は次回へ回す。開始位置を毎回ランダムにして循環させる
     * （先頭固定だと、末尾側の契約がいつまでも評価されない）。
     */
    @Value("${mannschaft.payment.eligibility-reconcile.max-per-run:20000}")
    private int reconcileMaxPerRun = 20_000;

    /** 受益者の ACTIVE/PAST_DUE 契約をすべて再判定する（所属の変更・終了のきっかけ）。 */
    public List<UUID> reevaluateBeneficiary(Long beneficiaryUserId) {
        if (beneficiaryUserId == null) {
            return List.of();
        }
        return process(membershipSubscriptionRepository.findEligibilityCandidateIdsByBeneficiary(
                beneficiaryUserId, MembershipEligibilityLossTxService.TARGET_STATUSES));
    }

    /** スコープ全体の ACTIVE/PAST_DUE 契約を再判定する（スコープの削除・アーカイブ・設定変更のきっかけ）。 */
    public List<UUID> reevaluateScope(ScopeKind scopeKind, Long scopeId) {
        if (scopeKind == null || scopeId == null) {
            return List.of();
        }
        List<UUID> candidates = membershipSubscriptionRepository.findEligibilityCandidateIdsByScope(
                scopeKind, scopeId, MembershipEligibilityLossTxService.TARGET_STATUSES);
        if (candidates.size() > scopeInlineLimit) {
            // 大きなスコープをここで処理すると event-pool を長時間占有する（S5）。取りこぼしではなく、
            // 日次整合バッチ（MembershipEligibilityReconcileBatchService）が拾う前提の意図的な委譲。
            log.warn("適格喪失の再判定: 対象が閾値を超えるため日次バッチへ委ねます scopeKind={}, scopeId={}, 対象={}, 閾値={}",
                    scopeKind, scopeId, candidates.size(), scopeInlineLimit);
            return List.of();
        }
        return process(candidates);
    }

    /**
     * 期末解約が未予約（または払い手退会由来）の契約を再判定する（日次整合バッチ）。
     * 処理で候補から外れていくため、オフセットではなく ID のキーセットで進める。
     *
     * <p>1 回に評価する件数は {@code reconcileMaxPerRun} が上限。ランダムな位置から始めて末尾で先頭へ折り返し、
     * 上限に達したら止める（残りは翌回。位置が毎回変わるので、長期的には全契約が評価される）。
     * 上限に達したことは WARN で残す。</p>
     */
    public List<UUID> reconcileAll() {
        EvaluationContext context = newContext();
        List<UUID> scheduled = new ArrayList<>();
        int[] counters = new int[2]; // [0]=評価, [1]=失敗
        List<UUID> first = membershipSubscriptionRepository.findReconcileCandidateIdsAfter(
                MIN_UUID, MembershipEligibilityLossTxService.TARGET_STATUSES, PageRequest.of(0, 1));
        if (first.isEmpty()) {
            log.info("適格喪失の日次整合: 評価={}, 予約={}, 失敗={}", 0, 0, 0);
            return List.of();
        }
        UUID start = randomStartWithin(first.get(0));
        boolean capped = scan(start, null, context, scheduled, counters);
        if (!capped) {
            // 末尾まで読み切った。開始位置より前（先頭から開始位置まで）を読む。
            capped = scan(MIN_UUID, start, context, scheduled, counters);
        }
        if (capped) {
            log.warn("適格喪失の日次整合: 1 回あたりの上限に達したため残りは翌回へ回します 評価={}, 上限={}",
                    counters[0], reconcileMaxPerRun);
        }
        log.info("適格喪失の日次整合: 評価={}, 予約={}, 失敗={}", counters[0], scheduled.size(), counters[1]);
        return List.copyOf(scheduled);
    }

    /**
     * 開始位置。UUIDv7 は時刻順なので、最小の候補 ID から現在時刻までの間でランダムに選ぶ
     * （契約は時間にほぼ一様に分布するため、毎回違う位置から始まり、上限で打ち切られても全契約が順に巡る）。
     */
    private static UUID randomStartWithin(UUID minId) {
        long minMsb = minId.getMostSignificantBits();
        long span = UuidV7.generate().getMostSignificantBits() - minMsb;
        long startMsb = span > 0 ? minMsb + java.util.concurrent.ThreadLocalRandom.current().nextLong(span) : minMsb;
        return new UUID(startMsb, 0L);
    }

    /** MySQL の BINARY(16) 比較（符号なしのバイト順）と同じ順序で比べる。 */
    private static int compareAsStored(UUID a, UUID b) {
        int msb = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return msb != 0 ? msb : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }

    /** {@code (afterId, untilId]} の範囲を上限件数まで評価する。上限に達したら true。 */
    private boolean scan(UUID afterId, UUID untilIdInclusive, EvaluationContext context, List<UUID> scheduled,
                         int[] counters) {
        UUID after = afterId;
        while (true) {
            int remaining = reconcileMaxPerRun - counters[0];
            if (remaining <= 0) {
                return true;
            }
            List<UUID> page = membershipSubscriptionRepository.findReconcileCandidateIdsAfter(
                    after, MembershipEligibilityLossTxService.TARGET_STATUSES,
                    PageRequest.of(0, Math.min(RECONCILE_PAGE_SIZE, remaining)));
            if (page.isEmpty()) {
                return false;
            }
            for (UUID id : page) {
                if (untilIdInclusive != null && compareAsStored(id, untilIdInclusive) > 0) {
                    return false;
                }
                if (counters[0] >= reconcileMaxPerRun) {
                    return true;
                }
                counters[0]++;
                Outcome outcome = runner.process(id, context);
                if (outcome == Outcome.SCHEDULED) {
                    scheduled.add(id);
                } else if (outcome == Outcome.FAILED) {
                    counters[1]++;
                }
            }
            after = page.get(page.size() - 1);
        }
    }

    private List<UUID> process(List<UUID> candidateIds) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        EvaluationContext context = newContext();
        List<UUID> scheduled = new ArrayList<>();
        int failed = 0;
        for (UUID id : candidateIds) {
            Outcome outcome = runner.process(id, context);
            if (outcome == Outcome.SCHEDULED) {
                scheduled.add(id);
            } else if (outcome == Outcome.FAILED) {
                failed++;
            }
        }
        log.info("適格喪失の再判定: 対象={}, 予約={}, 失敗={}（失敗は次回の再判定・日次バッチが拾い直す）",
                candidateIds.size(), scheduled.size(), failed);
        return List.copyOf(scheduled);
    }

    private EvaluationContext newContext() {
        return new EvaluationContext(new HashSet<>(withdrawalStateQueryService.findUserIdsWithPendingWithdrawal()));
    }
}
