package com.mannschaft.app.committee.repository;

import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 委員会リポジトリ。
 */
public interface CommitteeRepository extends JpaRepository<CommitteeEntity, Long> {

    /**
     * 組織の委員会一覧をページングで取得する。
     */
    Page<CommitteeEntity> findByOrganizationId(Long organizationId, Pageable pageable);

    /**
     * 組織の委員会一覧をステータスフィルタ付きでページングして取得する。
     */
    Page<CommitteeEntity> findByOrganizationIdAndStatus(Long organizationId, CommitteeStatus status, Pageable pageable);

    /**
     * 組織の非管理者に可視な委員会だけを、ページング前に抽出する。
     *
     * <p>「全項目を見られる行」は、本人が現役委員の委員会、または本人が作成した草案（DRAFT / CANCELLED_DRAFT）。
     * HIDDEN と草案は、この行にだけ含める（それ以外の人には存在を見せない）。
     * 現役本人の所属をEXISTSで照合し、履歴や重複所属があっても委員会行と総件数を増やさない。</p>
     *
     * <p>status 指定は、全項目を見られる行か、委員会が状態の開示（disclose_status）を選んだ行にだけ効かせる。
     * それ以外の行は status 指定時に一致扱いにしない（絞り込み結果の有無から、隠した状態を推測させない）。</p>
     */
    @Query(value = """
            SELECT c FROM CommitteeEntity c
            WHERE c.organizationId = :organizationId
              AND ((c.visibilityToOrg <> :hidden
                    AND c.status NOT IN (com.mannschaft.app.committee.entity.CommitteeStatus.DRAFT,
                                         com.mannschaft.app.committee.entity.CommitteeStatus.CANCELLED_DRAFT))
                   OR EXISTS (
                  SELECT m.id FROM CommitteeMemberEntity m
                  WHERE m.committeeId = c.id
                    AND m.userId = :userId
                    AND m.leftAt IS NULL
              )
                   OR (c.createdBy = :userId
                       AND c.status IN (com.mannschaft.app.committee.entity.CommitteeStatus.DRAFT,
                                        com.mannschaft.app.committee.entity.CommitteeStatus.CANCELLED_DRAFT)))
              AND (:status IS NULL OR (c.status = :status
                   AND (c.discloseStatus = true
                        OR EXISTS (
                  SELECT m2.id FROM CommitteeMemberEntity m2
                  WHERE m2.committeeId = c.id
                    AND m2.userId = :userId
                    AND m2.leftAt IS NULL
              )
                        OR (c.createdBy = :userId
                            AND c.status IN (com.mannschaft.app.committee.entity.CommitteeStatus.DRAFT,
                                             com.mannschaft.app.committee.entity.CommitteeStatus.CANCELLED_DRAFT)))))
            """, countQuery = """
            SELECT COUNT(c) FROM CommitteeEntity c
            WHERE c.organizationId = :organizationId
              AND ((c.visibilityToOrg <> :hidden
                    AND c.status NOT IN (com.mannschaft.app.committee.entity.CommitteeStatus.DRAFT,
                                         com.mannschaft.app.committee.entity.CommitteeStatus.CANCELLED_DRAFT))
                   OR EXISTS (
                  SELECT m.id FROM CommitteeMemberEntity m
                  WHERE m.committeeId = c.id
                    AND m.userId = :userId
                    AND m.leftAt IS NULL
              )
                   OR (c.createdBy = :userId
                       AND c.status IN (com.mannschaft.app.committee.entity.CommitteeStatus.DRAFT,
                                        com.mannschaft.app.committee.entity.CommitteeStatus.CANCELLED_DRAFT)))
              AND (:status IS NULL OR (c.status = :status
                   AND (c.discloseStatus = true
                        OR EXISTS (
                  SELECT m2.id FROM CommitteeMemberEntity m2
                  WHERE m2.committeeId = c.id
                    AND m2.userId = :userId
                    AND m2.leftAt IS NULL
              )
                        OR (c.createdBy = :userId
                            AND c.status IN (com.mannschaft.app.committee.entity.CommitteeStatus.DRAFT,
                                             com.mannschaft.app.committee.entity.CommitteeStatus.CANCELLED_DRAFT)))))
            """)
    Page<CommitteeEntity> findVisibleByOrganizationId(
            @Param("organizationId") Long organizationId,
            @Param("status") CommitteeStatus status,
            @Param("userId") Long userId,
            @Param("hidden") CommitteeVisibility hidden,
            Pageable pageable);

    /**
     * 同一組織内に同名の委員会が存在するか確認する。
     */
    boolean existsByOrganizationIdAndName(Long organizationId, String name);

    /** 委員会がその組織に存在するか（論理削除済みは含まない）。 */
    boolean existsByIdAndOrganizationId(Long id, Long organizationId);

    /** 通常の委員会書込みで親行を最初にロックする。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM CommitteeEntity c WHERE c.id = :committeeId")
    java.util.Optional<CommitteeEntity> findByIdForUpdate(@Param("committeeId") Long committeeId);

    /**
     * 組織脱退者が現役として所属する委員会を ID 順に悲観ロックして取得する。
     *
     * <p>委員会を先に一定順序でロックしてからメンバー行をロックすることで、複数委員会をまたぐ
     * クリーンアップ同士のロック順を固定する。親行のロックは、委員会メンバー追加時の FK 検査とも
     * 直列化される。</p>
     */
    @Query(value = """
            SELECT c.*
              FROM committees c
             WHERE c.organization_id = :organizationId
               AND EXISTS (
                   SELECT 1
                     FROM committee_members m
                    WHERE m.committee_id = c.id
                      AND m.user_id = :userId
                      AND m.left_at IS NULL
               )
             ORDER BY c.id ASC
             FOR UPDATE
            """, nativeQuery = true)
    List<CommitteeEntity> findActiveCommitteesByOrganizationAndUserForUpdate(
            @Param("organizationId") Long organizationId,
            @Param("userId") Long userId);
}
