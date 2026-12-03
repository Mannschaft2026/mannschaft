package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity;
import com.mannschaft.app.payment.repository.MembershipEligibilityReconcileCursorRepository;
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
    private final MembershipEligibilityReconcileCursorRepository cursorRepository;

    /**
     * スコープ単位の再判定（削除・アーカイブ・設定切替のイベント）をその場（event-pool）で処理する件数の上限。
     * 超える大きなスコープは event-pool を長時間占有するため、リスナー側では処理せず日次バッチへ委ねる（S5）。
     */
    @Value("${mannschaft.payment.eligibility.scope-inline-limit:200}")
    private int scopeInlineLimit = 200;

    /**
     * 日次バッチが 1 回に評価する契約数の上限（S4）。超えた分は次回へ回す。前回の終了位置はカーソル
     * （{@code membership_eligibility_reconcile_cursors}・SF3）に永続化し、翌回はその次から始める
     * （先頭固定だと末尾側の契約がいつまでも評価されない）。DB=予約中の契約は Stripe の実状態を 1 件ずつ取得して
     * 突き合わせるため、1 件あたり最大 300ms 程度（Stripe の往復）として、上限 5,000 件は約 25 分（ロック最大保持 40 分に収まる）。
     */
    @Value("${mannschaft.payment.eligibility-reconcile.max-per-run:5000}")
    private int reconcileMaxPerRun = 5_000;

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
     * 日次整合バッチ: ACTIVE/PAST_DUE の契約を、前回の終了位置の次から上限件数まで評価する（再検分の安全網）。
     *
     * <ul>
     *   <li>DB が未予約: 適格を再判定し、非適格なら期末解約を予約する（残っていた発行の意図があれば Stripe を揃える）。</li>
     *   <li>DB が予約中: Stripe の実状態を取得して突き合わせ、Stripe が予約なしなら新しい冪等キーで true を送り直す
     *       （どの窓が漏れても翌日には揃う）。払い手退会の復旧の最中は対象外。</li>
     * </ul>
     * 処理で候補から外れることはないため、オフセットではなく ID のキーセットで進める。上限に達したらその位置を
     * カーソルに永続化して止め（WARN）、末尾まで読み切ったらカーソルを先頭へ戻す。
     */
    public List<UUID> reconcileAll() {
        EvaluationContext context = newContext();
        MembershipEligibilityReconcileCursorEntity cursor = cursorRepository
                .findByCursorKey(MembershipEligibilityReconcileCursorEntity.SINGLETON_KEY)
                .orElseGet(() -> MembershipEligibilityReconcileCursorEntity.at(null));
        UUID after = cursor.getLastId() != null ? cursor.getLastId() : MIN_UUID;
        List<UUID> scheduled = new ArrayList<>();
        int evaluated = 0;
        int failed = 0;
        UUID lastEvaluated = null;
        boolean capped = false;
        outer:
        while (true) {
            int remaining = reconcileMaxPerRun - evaluated;
            if (remaining <= 0) {
                capped = true;
                break;
            }
            List<UUID> page = membershipSubscriptionRepository.findReconcileCandidateIdsAfter(
                    after, MembershipEligibilityLossTxService.TARGET_STATUSES,
                    PageRequest.of(0, Math.min(RECONCILE_PAGE_SIZE, remaining)));
            if (page.isEmpty()) {
                break;
            }
            for (UUID id : page) {
                if (evaluated >= reconcileMaxPerRun) {
                    capped = true;
                    break outer;
                }
                evaluated++;
                lastEvaluated = id;
                Outcome outcome = runner.process(id, context, true);
                if (outcome == Outcome.SCHEDULED) {
                    scheduled.add(id);
                } else if (outcome == Outcome.FAILED) {
                    failed++;
                }
            }
            after = page.get(page.size() - 1);
        }
        if (capped) {
            log.warn("適格喪失の日次整合: 1 回あたりの上限に達したため残りは翌回（カーソルの次）から評価します 評価={}, 上限={}",
                    evaluated, reconcileMaxPerRun);
        }
        try {
            cursor.advanceTo(capped ? lastEvaluated : null);
            cursorRepository.save(cursor);
        } catch (Exception e) {
            // カーソルを残せなくても評価自体は済んでいる。次回は前回の位置（または先頭）から再評価するだけ。
            log.error("適格喪失の日次整合: カーソルの保存に失敗しました（次回は前回の位置から評価し直します）", e);
        }
        log.info("適格喪失の日次整合: 評価={}, 予約={}, 失敗={}", evaluated, scheduled.size(), failed);
        return List.copyOf(scheduled);
    }

    private List<UUID> process(List<UUID> candidateIds) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        EvaluationContext context = newContext();
        List<UUID> scheduled = new ArrayList<>();
        int failed = 0;
        for (UUID id : candidateIds) {
            Outcome outcome = runner.process(id, context, false);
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
