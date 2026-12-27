package com.mannschaft.app.admin.repository;

import com.mannschaft.app.admin.FeedbackStatus;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/**
 * フィードバック投稿リポジトリ。
 */
public interface FeedbackSubmissionRepository extends JpaRepository<FeedbackSubmissionEntity, Long> {

    /** 意見の行を排他ロック付きで読む。同じ意見への投票の「重複の判定と保存」を直列化する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM FeedbackSubmissionEntity f WHERE f.id = :id")
    Optional<FeedbackSubmissionEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * スコープとステータスでフィードバック一覧を新しい順に取得する。
     * 同時刻の行がページ間で重複・欠落しないよう id で全順序にする。
     */
    Page<FeedbackSubmissionEntity> findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDescIdDesc(
            String scopeType, Long scopeId, FeedbackStatus status, Pageable pageable);

    /**
     * スコープでフィードバック一覧を新しい順に取得する。同時刻の行は id の降順。
     */
    Page<FeedbackSubmissionEntity> findByScopeTypeAndScopeIdOrderByCreatedAtDescIdDesc(
            String scopeType, Long scopeId, Pageable pageable);

    /**
     * 投稿者でフィードバック一覧を取得する。
     */
    Page<FeedbackSubmissionEntity> findBySubmittedByOrderByCreatedAtDesc(
            Long submittedBy, Pageable pageable);

    /**
     * プラットフォームスコープ（scopeId IS NULL）のステータス別件数を取得する。
     */
    @Query("SELECT COUNT(f) FROM FeedbackSubmissionEntity f WHERE f.scopeType = :scopeType AND f.scopeId IS NULL AND f.status = :status")
    long countByScopeTypeAndScopeIdIsNullAndStatus(String scopeType, FeedbackStatus status);

    /**
     * ステータス別の件数を取得する。
     */
    long countByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, FeedbackStatus status);

    /**
     * プラットフォームスコープ（scopeId IS NULL）のフィードバックを全件取得する。
     */
    Page<FeedbackSubmissionEntity> findByScopeTypeAndScopeIdIsNullOrderByCreatedAtDesc(
            String scopeType, Pageable pageable);

    /**
     * プラットフォームスコープ（scopeId IS NULL）をステータスでフィルタリングして取得する。
     */
    Page<FeedbackSubmissionEntity> findByScopeTypeAndScopeIdIsNullAndStatusOrderByCreatedAtDesc(
            String scopeType, FeedbackStatus status, Pageable pageable);
}
