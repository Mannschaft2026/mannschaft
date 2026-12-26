package com.mannschaft.app.onboarding.repository;

import com.mannschaft.app.onboarding.OnboardingProgressStatus;
import com.mannschaft.app.onboarding.entity.OnboardingProgressEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * オンボーディング進捗リポジトリ。
 */
public interface OnboardingProgressRepository extends JpaRepository<OnboardingProgressEntity, Long> {

    /**
     * テンプレートIDとユーザーIDで進捗を取得する。
     */
    Optional<OnboardingProgressEntity> findByTemplateIdAndUserId(Long templateId, Long userId);

    /**
     * スコープとステータスで進捗をページング取得する。
     */
    Page<OnboardingProgressEntity> findByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, OnboardingProgressStatus status, Pageable pageable);

    /**
     * 進捗を行ロック付きで取得する。完了・スキップ・リセットを同じ進捗について直列にする。
     *
     * <p>トランザクションの最初の問い合わせとして呼ぶこと。先に通常の SELECT を発行すると、REPEATABLE READ の
     * スナップショットがロック待ちの前に固定され、相手がコミットした完了記録が見えなくなる。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM OnboardingProgressEntity p WHERE p.id = :id")
    Optional<OnboardingProgressEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * ユーザーIDとステータスで進捗を取得する。
     */
    List<OnboardingProgressEntity> findByUserIdAndStatus(Long userId, OnboardingProgressStatus status);

    /**
     * 期限超過通知の対象を取得する（陣 A2b・再開時の下限）。
     *
     * <p>条件は次の3つ（仕様 F02.4「超過通知は1メンバーにつき1回のみ」）。</p>
     * <ul>
     *   <li>期限超過: {@code deadline_at < now}</li>
     *   <li>鮮度下限: {@code deadline_at >= freshnessFrom}（停止・閉鎖明けに、とうに過ぎた期限の超過通知を
     *       まとめて送らない。期限から一定日数を過ぎた超過は通知の役目を終えたとみなす）</li>
     *   <li>1回限り: {@code last_reminded_at IS NULL OR last_reminded_at < deadline_at}
     *       （期限後に一度でも送っていれば対象外。期限前リマインドの送信履歴は期限より前なので妨げない）</li>
     * </ul>
     * <p>同じ判定は {@code OnboardingReminderRunner} が独立トランザクション内で読み直して再度行う。</p>
     *
     * @param status        対象ステータス（{@code IN_PROGRESS}）
     * @param now           判定基準時刻（JST の壁時計）
     * @param freshnessFrom 鮮度下限（これより前に期限を迎えた進捗は対象外）
     * @return 期限超過通知の対象進捗
     */
    @Query("SELECT p FROM OnboardingProgressEntity p WHERE p.status = :status"
            + " AND p.deadlineAt < :now AND p.deadlineAt >= :freshnessFrom"
            + " AND (p.lastRemindedAt IS NULL OR p.lastRemindedAt < p.deadlineAt)")
    List<OnboardingProgressEntity> findOverdueReminderTargets(
            @Param("status") OnboardingProgressStatus status,
            @Param("now") LocalDateTime now,
            @Param("freshnessFrom") LocalDateTime freshnessFrom);

    /**
     * ステータスと期限日時の範囲で進捗を取得する。
     */
    List<OnboardingProgressEntity> findByStatusAndDeadlineAtBetween(OnboardingProgressStatus status, LocalDateTime from, LocalDateTime to);

    /**
     * 本人の進捗を新しく始まった順に取得する。
     */
    List<OnboardingProgressEntity> findByUserIdOrderByStartedAtDescIdDesc(Long userId);

    /**
     * 本人の進捗をステータスで絞り、新しく始まった順に取得する。
     */
    List<OnboardingProgressEntity> findByUserIdAndStatusOrderByStartedAtDescIdDesc(Long userId, OnboardingProgressStatus status);

    /**
     * ユーザーがいずれかのテンプレートの進捗を持つか（状態を問わない）。
     */
    boolean existsByUserIdAndTemplateIdIn(Long userId, Collection<Long> templateIds);

    /**
     * スコープで進捗をページング取得する（ステータス指定なし）。
     */
    Page<OnboardingProgressEntity> findByScopeTypeAndScopeId(String scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープとステータスで進捗をリスト取得する。
     */
    List<OnboardingProgressEntity> findByScopeTypeAndScopeIdAndStatus(String scopeType, Long scopeId, OnboardingProgressStatus status);

    /**
     * テンプレートIDとステータスで進捗数をカウントする。
     */
    long countByTemplateIdAndStatus(Long templateId, OnboardingProgressStatus status);

    /**
     * ユーザーID・スコープ・ステータスで進捗を取得する。
     */
    List<OnboardingProgressEntity> findByUserIdAndScopeTypeAndScopeIdAndStatus(Long userId, String scopeType, Long scopeId, OnboardingProgressStatus status);
}
