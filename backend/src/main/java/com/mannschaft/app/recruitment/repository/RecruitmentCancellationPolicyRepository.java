package com.mannschaft.app.recruitment.repository;

import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentCancellationPolicyEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

/**
 * F03.11 募集型予約: キャンセルポリシーリポジトリ (Phase 5a)。
 */
public interface RecruitmentCancellationPolicyRepository extends JpaRepository<RecruitmentCancellationPolicyEntity, Long> {

    List<RecruitmentCancellationPolicyEntity> findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
            RecruitmentScopeType scopeType, Long scopeId);

    /** アーカイブの待機後にも有効・同じスコープの行だけを使う。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RecruitmentCancellationPolicyEntity> findByIdAndScopeTypeAndScopeId(
            Long id, RecruitmentScopeType scopeType, Long scopeId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM RecruitmentCancellationPolicyEntity p WHERE p.id = :id")
    Optional<RecruitmentCancellationPolicyEntity> findByIdForUpdate(Long id);

    // 旧募集が直接持つ参照は、募集が削除・モデレーション非表示でも料金の記録として保護する。
    // 旧募集が別のポリシーを選び直した後も、確定済み料金の適用段階を残す。
    String IN_USE = """
            (EXISTS (SELECT 1 FROM recruitment_templates t
                     WHERE t.default_cancellation_policy_id = p.id AND t.deleted_at IS NULL
                       AND t.scope_type = p.scope_type AND t.scope_id = p.scope_id
                       AND p.is_template_policy = TRUE)
             OR EXISTS (SELECT 1 FROM recruitment_listings l WHERE l.cancellation_policy_id = p.id)
             OR EXISTS (SELECT 1 FROM recruitment_cancellation_policy_tiers tier
                        JOIN recruitment_cancellation_records r ON r.applied_tier_id = tier.id
                        WHERE tier.policy_id = p.id))
            """;

    @Query(value = "SELECT COUNT(*) FROM recruitment_cancellation_policies p WHERE p.id = :id AND " + IN_USE,
            nativeQuery = true)
    long countUsedPolicyById(Long id);

    @Query(value = """
            SELECT p.id FROM recruitment_cancellation_policies p
            WHERE p.scope_type = :scopeType AND p.scope_id = :scopeId AND p.deleted_at IS NULL
              AND
            """ + IN_USE, nativeQuery = true)
    List<Number> findUsedPolicyIdsByScope(String scopeType, Long scopeId);
}
