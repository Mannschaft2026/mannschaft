package com.mannschaft.app.translation.repository;

import com.mannschaft.app.translation.entity.ContentTranslationEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 翻訳コンテンツリポジトリ。
 */
public interface ContentTranslationRepository extends JpaRepository<ContentTranslationEntity, Long> {

    /**
     * 原文種別・原文ID・言語で翻訳コンテンツを取得する（未削除）。
     *
     * @param sourceType 原文種別
     * @param sourceId   原文ID
     * @param language   言語コード
     * @return 翻訳コンテンツ
     */
    Optional<ContentTranslationEntity> findBySourceTypeAndSourceIdAndLanguageAndDeletedAtIsNull(
            String sourceType, Long sourceId, String language);

    /**
     * 原文種別・原文ID・言語・スコープで翻訳コンテンツを取得する（未削除）。
     * BOLA是正: 原文ID直指定に対し、path スコープ（scopeType/scopeId）配下かを束縛する。
     *
     * @param sourceType 原文種別
     * @param sourceId   原文ID
     * @param language   言語コード
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @return 翻訳コンテンツ
     */
    Optional<ContentTranslationEntity> findBySourceTypeAndSourceIdAndLanguageAndScopeTypeAndScopeIdAndDeletedAtIsNull(
            String sourceType, Long sourceId, String language, String scopeType, Long scopeId);

    /**
     * 原文種別・原文IDで全言語の翻訳コンテンツを取得する（未削除）。
     * 利用可能言語の一覧取得に使用する。
     *
     * @param sourceType 原文種別
     * @param sourceId   原文ID
     * @return 翻訳コンテンツリスト
     */
    List<ContentTranslationEntity> findBySourceTypeAndSourceIdAndDeletedAtIsNull(
            String sourceType, Long sourceId);

    /**
     * 原文種別・原文ID・スコープで全言語の翻訳コンテンツを取得する（未削除）。
     * BOLA是正: 原文ID直指定に対し、path スコープ（scopeType/scopeId）配下かを束縛する。
     *
     * @param sourceType 原文種別
     * @param sourceId   原文ID
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @return 翻訳コンテンツリスト
     */
    List<ContentTranslationEntity> findBySourceTypeAndSourceIdAndScopeTypeAndScopeIdAndDeletedAtIsNull(
            String sourceType, Long sourceId, String scopeType, Long scopeId);

    /**
     * IDとスコープで翻訳コンテンツを取得する（未削除）。
     * BOLA是正: 対象ID直指定に対し、path スコープ（scopeType/scopeId）配下かを束縛する。
     *
     * @param id        翻訳コンテンツID
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 翻訳コンテンツ
     */
    Optional<ContentTranslationEntity> findByIdAndScopeTypeAndScopeIdAndDeletedAtIsNull(
            Long id, String scopeType, Long scopeId);

    /**
     * スコープに紐づく翻訳コンテンツを作成日時降順で取得する（未削除）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 翻訳コンテンツリスト
     */
    List<ContentTranslationEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderByCreatedAtDesc(
            String scopeType, Long scopeId);

    /**
     * 原文種別・原文ID・ステータスで翻訳コンテンツを取得する（未削除）。
     * NEEDS_UPDATEバッチ処理等に使用する。
     *
     * @param sourceType 原文種別
     * @param sourceId   原文ID
     * @param status     ステータス
     * @return 翻訳コンテンツリスト
     */
    List<ContentTranslationEntity> findBySourceTypeAndSourceIdAndStatusAndDeletedAtIsNull(
            String sourceType, Long sourceId, String status);

    /**
     * 原文種別・原文ID・ステータス・スコープで翻訳コンテンツを取得する（未削除）。
     * BOLA是正: 原文ID直指定に対し、path スコープ（scopeType/scopeId）配下かを束縛する。
     *
     * @param sourceType 原文種別
     * @param sourceId   原文ID
     * @param status     ステータス
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @return 翻訳コンテンツリスト
     */
    List<ContentTranslationEntity> findBySourceTypeAndSourceIdAndStatusAndScopeTypeAndScopeIdAndDeletedAtIsNull(
            String sourceType, Long sourceId, String status, String scopeType, Long scopeId);

    /**
     * スコープ内の翻訳コンテンツをフィルタ付きページネーションで取得する（未削除）。
     * 各フィルタはnull指定で無視される。
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param status     ステータスフィルタ（null許容）
     * @param language   言語フィルタ（null許容）
     * @param sourceType コンテンツ種別フィルタ（null許容）
     * @param pageable   ページネーション情報
     * @return ページネーション結果
     */
    @Query("""
            SELECT ct FROM ContentTranslationEntity ct
            WHERE ct.scopeType = :scopeType
              AND ct.scopeId = :scopeId
              AND ct.deletedAt IS NULL
              AND (:status IS NULL OR ct.status = :status)
              AND (:language IS NULL OR ct.language = :language)
              AND (:sourceType IS NULL OR ct.sourceType = :sourceType)
            """)
    Page<ContentTranslationEntity> findByScope(
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId,
            @Param("status") String status,
            @Param("language") String language,
            @Param("sourceType") String sourceType,
            Pageable pageable);

    /**
     * {@link #findByScope} と同じ条件で、指定の原文種別（閉鎖中の範囲外。ナレッジベース等）を除いて取得する（陣 A3-5b）。
     *
     * <p>保存値の表記揺れ（小文字・ハイフン・前後空白）も除外できるよう、
     * {@code ExtendedScopeTypeGuard#normalize} と同じ正規化をかけて比較する。</p>
     *
     * @param excludedSourceTypes 除外する原文種別（正規化済み。空でないこと）
     */
    @Query("""
            SELECT ct FROM ContentTranslationEntity ct
            WHERE ct.scopeType = :scopeType
              AND ct.scopeId = :scopeId
              AND ct.deletedAt IS NULL
              AND (:status IS NULL OR ct.status = :status)
              AND (:language IS NULL OR ct.language = :language)
              AND (:sourceType IS NULL OR ct.sourceType = :sourceType)
              AND UPPER(REPLACE(TRIM(ct.sourceType), '-', '_')) NOT IN :excludedSourceTypes
            """)
    Page<ContentTranslationEntity> findByScopeExcludingSourceTypes(
            @Param("scopeType") String scopeType,
            @Param("scopeId") Long scopeId,
            @Param("status") String status,
            @Param("language") String language,
            @Param("sourceType") String sourceType,
            @Param("excludedSourceTypes") java.util.Collection<String> excludedSourceTypes,
            Pageable pageable);
}
