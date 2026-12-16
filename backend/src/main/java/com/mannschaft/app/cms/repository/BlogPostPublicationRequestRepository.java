package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 掲載申請のリポジトリ（CMP-261207-0834）。
 *
 * <p>ロックの取得順は「掲載元の個人記事行（{@code BlogPostRepository#findForPublicationUpdate}）→ 申請行 → 写し行 →
 * 容量の契約行」に固定する（申請・承認・即掲載・取り下げ・連動のすべてで守る）。</p>
 */
public interface BlogPostPublicationRequestRepository extends JpaRepository<BlogPostPublicationRequestEntity, UUID> {

    /** 審査・取消・取り下げで申請行を行ロック付きで取る（掲載元の記事行をロックした後に呼ぶ）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM BlogPostPublicationRequestEntity r WHERE r.id = :id")
    Optional<BlogPostPublicationRequestEntity> findByIdForUpdate(@Param("id") UUID id);

    /** 申請の見出し（ロックを取らず、エンティティも読み込まない）。 */
    @Query("SELECT new com.mannschaft.app.cms.repository.PublicationRequestHeader("
            + "r.id, r.sourcePostId, r.teamId, r.organizationId, r.applicantId) "
            + "FROM BlogPostPublicationRequestEntity r WHERE r.id = :id")
    Optional<PublicationRequestHeader> findHeaderById(@Param("id") UUID id);

    /** 掲載元の記事の申請を状態で絞って取る（連動の取消・PENDING の重複確認）。 */
    List<BlogPostPublicationRequestEntity> findBySourcePostIdAndStatusIn(
            Long sourcePostId, Collection<PublicationRequestStatus> statuses);

    /** 記事×掲載チームの PENDING の有無。 */
    boolean existsBySourcePostIdAndTeamIdAndStatus(Long sourcePostId, Long teamId, PublicationRequestStatus status);

    /** 記事×掲載組織の PENDING の有無。 */
    boolean existsBySourcePostIdAndOrganizationIdAndStatus(
            Long sourcePostId, Long organizationId, PublicationRequestStatus status);

    /** 申請者の申請（退会の連動）。 */
    List<BlogPostPublicationRequestEntity> findByApplicantIdAndStatusIn(
            Long applicantId, Collection<PublicationRequestStatus> statuses);

    /**
     * 退会の確定（強匿名化）で申請者の全申請行の {@code applicant_id} を NULL にする。ほかの列は変えない。
     * 何度呼んでも結果は同じ（冪等）。
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE BlogPostPublicationRequestEntity r SET r.applicantId = NULL WHERE r.applicantId = :applicantId")
    int anonymizeApplicant(@Param("applicantId") Long applicantId);
}
