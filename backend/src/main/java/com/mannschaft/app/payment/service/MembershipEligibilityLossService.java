package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.EvaluationContext;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
        return process(membershipSubscriptionRepository.findEligibilityCandidateIdsByScope(
                scopeKind, scopeId, MembershipEligibilityLossTxService.TARGET_STATUSES));
    }

    /**
     * 期末解約が未予約（または払い手退会由来）の全契約を再判定する（日次整合バッチ）。
     * 処理で候補から外れていくため、オフセットではなく ID のキーセットで進める。
     */
    public List<UUID> reconcileAll() {
        EvaluationContext context = newContext();
        List<UUID> scheduled = new ArrayList<>();
        UUID after = MIN_UUID;
        int evaluated = 0;
        int failed = 0;
        while (true) {
            List<UUID> page = membershipSubscriptionRepository.findReconcileCandidateIdsAfter(
                    after, MembershipEligibilityLossTxService.TARGET_STATUSES, PageRequest.of(0, RECONCILE_PAGE_SIZE));
            if (page.isEmpty()) {
                break;
            }
            for (UUID id : page) {
                evaluated++;
                Outcome outcome = runner.process(id, context);
                if (outcome == Outcome.SCHEDULED) {
                    scheduled.add(id);
                } else if (outcome == Outcome.FAILED) {
                    failed++;
                }
            }
            after = page.get(page.size() - 1);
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
