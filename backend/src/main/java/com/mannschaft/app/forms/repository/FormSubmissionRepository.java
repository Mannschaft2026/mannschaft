package com.mannschaft.app.forms.repository;

import com.mannschaft.app.forms.SubmissionStatus;
import com.mannschaft.app.forms.entity.FormSubmissionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * フォーム提出リポジトリ。
 */
public interface FormSubmissionRepository extends JpaRepository<FormSubmissionEntity, Long> {

    /**
     * F08.7.1/06: 大会提出枠（tournament_submission_requirement.id）に紐付く全提出を取得する。
     *
     * <p>提出状況ダッシュボード（未提出/提出済/受理/差戻し）の集計に使う。論理削除は
     * {@code @SQLRestriction} で除外される。</p>
     */
    List<FormSubmissionEntity> findByTournamentSubmissionRequirementId(UUID tournamentSubmissionRequirementId);

    /**
     * F08.7.1/06: 大会提出枠 + scope（提出チーム）で提出を取得する。
     *
     * <p>提出 = 自チーム単位（{@code scopeType='TEAM'} / {@code scopeId=teamId}）で 1 件に正規化されるため、
     * 当該チームの既存提出（再提出の差し戻しフロー）を引くために使う。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<FormSubmissionEntity> findByTournamentSubmissionRequirementIdAndScopeTypeAndScopeId(
            UUID tournamentSubmissionRequirementId, String scopeType, Long scopeId);

    /**
     * テンプレートに紐付く提出一覧をページング取得する。
     */
    Page<FormSubmissionEntity> findByTemplateIdOrderByCreatedAtDesc(Long templateId, Pageable pageable);

    /**
     * テンプレートに紐付く提出をステータス指定でページング取得する。
     */
    Page<FormSubmissionEntity> findByTemplateIdAndStatusOrderByCreatedAtDesc(
            Long templateId, SubmissionStatus status, Pageable pageable);

    /**
     * ユーザーのスコープ内提出一覧をページング取得する。
     */
    Page<FormSubmissionEntity> findBySubmittedByAndScopeTypeAndScopeIdOrderByCreatedAtDesc(
            Long submittedBy, String scopeType, Long scopeId, Pageable pageable);

    /**
     * ユーザーのスコープ内提出一覧をテンプレートで絞って取得する。
     */
    Page<FormSubmissionEntity> findBySubmittedByAndScopeTypeAndScopeIdAndTemplateIdOrderByCreatedAtDescIdDesc(
            Long submittedBy, String scopeType, Long scopeId, Long templateId, Pageable pageable);

    /**
     * ユーザーのスコープ内提出一覧を状態（と任意でテンプレート）で絞り、最後に更新した順に取得する。
     */
    @Query("SELECT s FROM FormSubmissionEntity s WHERE s.submittedBy = :submittedBy "
            + "AND s.scopeType = :scopeType AND s.scopeId = :scopeId AND s.status IN :statuses "
            + "AND (:templateId IS NULL OR s.templateId = :templateId) "
            + "ORDER BY s.updatedAt DESC, s.id DESC")
    Page<FormSubmissionEntity> findMineByStatuses(
            @Param("submittedBy") Long submittedBy, @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId, @Param("templateId") Long templateId,
            @Param("statuses") Collection<SubmissionStatus> statuses, Pageable pageable);

    /**
     * IDと提出者IDで編集対象を取得し、添付更新・削除の並行実行を直列化する。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<FormSubmissionEntity> findByIdAndSubmittedBy(Long id, Long submittedBy);

    /**
     * テンプレート行を提出行より先にロックするための、提出の不変項目だけの取得（ロックもエンティティ読込もしない）。
     */
    @Query("SELECT s.templateId AS templateId, s.scopeType AS scopeType, s.scopeId AS scopeId "
            + "FROM FormSubmissionEntity s WHERE s.id = :id AND s.submittedBy = :submittedBy")
    Optional<SubmissionTarget> findTargetByIdAndSubmittedBy(
            @Param("id") Long id, @Param("submittedBy") Long submittedBy);

    /** {@link #findTargetByIdAndSubmittedBy} の射影。 */
    interface SubmissionTarget {
        Long getTemplateId();

        String getScopeType();

        Long getScopeId();
    }

    /**
     * 提出上限の件数に入る提出（下書き・大会の提出・論理削除を除く）を数える。テンプレート行のロックを取った後に、
     * READ COMMITTED で呼ぶ。提出行はロックしない（別フォームの提出や PDF 生成中の行を待たないため）。
     */
    @Query("SELECT COUNT(s) FROM FormSubmissionEntity s WHERE s.templateId = :templateId "
            + "AND s.submittedBy = :submittedBy "
            + "AND s.status <> com.mannschaft.app.forms.SubmissionStatus.DRAFT "
            + "AND s.tournamentSubmissionRequirementId IS NULL")
    long countForLimit(@Param("templateId") Long templateId, @Param("submittedBy") Long submittedBy);

    /**
     * 同一提出物の派生 PDF 再生成を直列化するため、提出行を排他取得する。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM FormSubmissionEntity s WHERE s.id = :id")
    Optional<FormSubmissionEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * テンプレートとユーザーの提出回数を取得する。
     */
    long countByTemplateIdAndSubmittedBy(Long templateId, Long submittedBy);

    /**
     * テンプレートのステータス別提出件数を取得する。
     */
    long countByTemplateIdAndStatus(Long templateId, SubmissionStatus status);

    /**
     * F05.7 Phase 11 第四陣 4-B: ユーザー横断「自分の提出」一覧をページング取得する。
     *
     * <p>{@code GET /api/v1/me/form-submissions} 用。スコープを問わず提出者で絞り込む。</p>
     */
    Page<FormSubmissionEntity> findBySubmittedByOrderByCreatedAtDesc(Long submittedBy, Pageable pageable);

    /**
     * F05.7 Phase 11 第四陣 4-B: テンプレート別の提出一覧（フィルタなし、ページングなし）。
     *
     * <p>CSV エクスポート用に全件を一度に取り出す。テンプレート単位の最大件数は
     * 設計書 §5 によりスコープあたり 1 件あたり上限なしのため、必要に応じて
     * limit を別途設けることを推奨。現状は素直に全件返す。</p>
     */
    List<FormSubmissionEntity> findByTemplateIdOrderByCreatedAtDesc(Long templateId);

    /**
     * F05.7 Phase 11 第四陣 4-B: テンプレートに対して、指定ユーザーが SUBMITTED 以降の
     * 提出をしているかを判定する。リマインド対象の絞り込みに使う（既に提出済みのユーザーは
     * 対象外とする）。
     */
    @Query("""
        SELECT s.submittedBy FROM FormSubmissionEntity s
        WHERE s.templateId = :templateId
          AND s.deletedAt IS NULL
          AND s.status <> com.mannschaft.app.forms.SubmissionStatus.DRAFT
          AND s.submittedBy IN :userIds
        """)
    List<Long> findSubmittedUserIds(Long templateId, List<Long> userIds);
}
