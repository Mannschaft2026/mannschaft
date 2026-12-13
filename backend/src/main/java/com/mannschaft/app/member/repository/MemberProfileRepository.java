package com.mannschaft.app.member.repository;

import com.mannschaft.app.member.entity.MemberProfileEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * メンバープロフィールリポジトリ。
 */
public interface MemberProfileRepository extends JpaRepository<MemberProfileEntity, Long> {

    /** 論理削除されたページも含むチーム紹介から、完全削除済みアカウントの参照だけを解除する。 */
    @Modifying
    @Query(value = "UPDATE member_profiles SET user_id = NULL WHERE user_id = :userId "
            + "AND team_page_id IN (SELECT id FROM team_pages WHERE team_id IS NOT NULL)", nativeQuery = true)
    int unlinkPurgedTeamMember(@Param("userId") Long userId);

    /**
     * ページ内メンバーを表示順で取得する。
     */
    List<MemberProfileEntity> findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(Long teamPageId);

    /**
     * ページ内メンバーのうち表示中のものだけをページング取得する（非管理者向け。
     * 検分修正 3巡目・P1: is_visible=false の行を一覧から除外する）。
     */
    Page<MemberProfileEntity> findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(Long teamPageId, Pageable pageable);

    /**
     * ページ内メンバーを全件表示順で取得する（管理者用）。
     */
    List<MemberProfileEntity> findByTeamPageIdOrderBySortOrder(Long teamPageId);

    /**
     * ページ内メンバーをページング取得する。
     */
    Page<MemberProfileEntity> findByTeamPageIdOrderBySortOrder(Long teamPageId, Pageable pageable);

    /**
     * 同一ページでのユーザー重複チェック。
     */
    boolean existsByTeamPageIdAndUserId(Long teamPageId, Long userId);

    /**
     * 同一ページに登録済みのユーザーIDを一括で取得する（一括コピー・登録の重複判定の N+1 回避用）。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT m.userId FROM MemberProfileEntity m WHERE m.teamPageId = :teamPageId AND m.userId IN :userIds")
    List<Long> findUserIdsByTeamPageIdAndUserIdIn(
            @org.springframework.data.repository.query.Param("teamPageId") Long teamPageId,
            @org.springframework.data.repository.query.Param("userIds") java.util.Collection<Long> userIds);

    /**
     * ページIDとユーザーIDで取得する。
     */
    Optional<MemberProfileEntity> findByTeamPageIdAndUserId(Long teamPageId, Long userId);

    /**
     * 写真更新の最終境界。認可時点からの所属・本人・表示状態の変化を条件付き更新で検出する。
     */
    @Modifying
    @Query("UPDATE MemberProfileEntity m SET m.photoS3Key = :photoKey "
            + "WHERE m.id = :profileId AND m.teamPageId = :teamPageId "
            + "AND m.userId = :userId AND m.isVisible = true "
            + "AND EXISTS (SELECT p.id FROM TeamPageEntity p WHERE p.id = :teamPageId "
            + "AND p.teamId IS NOT NULL AND p.allowSelfEdit = true "
            + "AND p.status = com.mannschaft.app.member.PageStatus.PUBLISHED)")
    int updatePhotoS3KeyIfCurrent(
            @Param("profileId") Long profileId,
            @Param("teamPageId") Long teamPageId,
            @Param("userId") Long userId,
            @Param("photoKey") String photoKey);

    /**
     * ユーザー別掲載一覧。
     */
    List<MemberProfileEntity> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * メンバー番号または表示名で検索する（コンボボックス用）。
     */
    @Query("SELECT m FROM MemberProfileEntity m WHERE m.teamPageId = :teamPageId " +
            "AND (m.memberNumber LIKE :numberQuery OR m.displayName LIKE :nameQuery) " +
            "AND m.isVisible = true " +
            "ORDER BY CASE WHEN m.memberNumber = :exactNumber THEN 0 ELSE 1 END, m.sortOrder")
    List<MemberProfileEntity> lookupMembers(
            @Param("teamPageId") Long teamPageId,
            @Param("numberQuery") String numberQuery,
            @Param("nameQuery") String nameQuery,
            @Param("exactNumber") String exactNumber,
            Pageable pageable);

    /**
     * ページIDで全プロフィールを削除する。
     */
    void deleteByTeamPageId(Long teamPageId);
}
