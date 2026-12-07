package com.mannschaft.app.recruitment.repository;

import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentCancellationPolicyTierEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

/**
 * F03.11 募集型予約: キャンセルポリシー段階リポジトリ (Phase 5a)。
 */
public interface RecruitmentCancellationPolicyTierRepository extends JpaRepository<RecruitmentCancellationPolicyTierEntity, Long> {

    /**
     * §5.9 計算用: 指定 policy の有効な段階を tier_order 昇順で取得。
     */
    List<RecruitmentCancellationPolicyTierEntity> findByPolicyIdOrderByTierOrderAsc(Long policyId);

    /** スコープの有効なポリシーに属する段階をまとめて取得する。 */
    @Query("""
            SELECT tier FROM RecruitmentCancellationPolicyTierEntity tier, RecruitmentCancellationPolicyEntity policy
            WHERE tier.policyId = policy.id AND policy.scopeType = :scopeType AND policy.scopeId = :scopeId
            ORDER BY tier.policyId, tier.tierOrder
            """)
    List<RecruitmentCancellationPolicyTierEntity> findByPolicyScope(RecruitmentScopeType scopeType, Long scopeId);

    /**
     * 4段階上限チェック用。
     */
    long countByPolicyId(Long policyId);

    void deleteByPolicyId(Long policyId);
}
