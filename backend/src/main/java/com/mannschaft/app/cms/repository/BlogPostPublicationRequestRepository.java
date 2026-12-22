package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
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
     * 掲載元の記事の申請のうち、状態が {@code from} の行を一括で {@code to} へ遷移させる（CMP-261207-0834。連動の取消）。
     * 遷移先は呼び出し側が遷移表（{@code PublicationRequestTransitions}）で引いた値を渡す。審査者・審査時刻は変えず、
     * {@code version} を進める。申請の件数に比例しない 1 本の UPDATE。
     *
     * @return 遷移させた行数
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE BlogPostPublicationRequestEntity r SET r.status = :to, r.version = r.version + 1, "
            + "r.updatedAt = :now WHERE r.sourcePostId IN :sourcePostIds AND r.status = :from")
    int transitionBySourcePostIdIn(@Param("sourcePostIds") Collection<Long> sourcePostIds,
                                   @Param("from") PublicationRequestStatus from,
                                   @Param("to") PublicationRequestStatus to,
                                   @Param("now") Instant now);

    /**
     * 掲載元の記事の全申請行を行ロックする（CMP-261207-0834。連動の取り下げで、掲載元の記事行の次・写し行の前に取る）。
     *
     * @param sourcePostIds 掲載元の記事 ID
     * @return ロックした申請の ID（BINARY(16)。件数を数える用で、中身は使わない）
     */
    @Query(value = "SELECT id FROM blog_post_publication_requests WHERE source_post_id IN (:sourcePostIds) "
            + "ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Object> lockBySourcePostIdIn(@Param("sourcePostIds") Collection<Long> sourcePostIds);

    /**
     * 申請 ID を指定して、状態が {@code from} の行を一括で {@code to} へ遷移させる（CMP-261207-0834。写しが指す申請の
     * 連動の取り下げ）。写しから外れた旧版の申請行は呼び出し側が渡さない。審査者・審査時刻は変えず、{@code version} を
     * 進める。件数に比例しない 1 本の UPDATE。
     *
     * @return 遷移させた行数
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE BlogPostPublicationRequestEntity r SET r.status = :to, r.version = r.version + 1, "
            + "r.updatedAt = :now WHERE r.id IN :ids AND r.status = :from")
    int transitionByIdIn(@Param("ids") Collection<UUID> ids,
                         @Param("from") PublicationRequestStatus from,
                         @Param("to") PublicationRequestStatus to,
                         @Param("now") Instant now);

    /**
     * 退会の確定（強匿名化）で申請者の全申請行の {@code applicant_id} を NULL にする。ほかの列は変えない。
     * 何度呼んでも結果は同じ（冪等）。
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE BlogPostPublicationRequestEntity r SET r.applicantId = NULL WHERE r.applicantId = :applicantId")
    int anonymizeApplicant(@Param("applicantId") Long applicantId);

    /**
     * 退会の確定（強匿名化）で、その利用者が承認・却下・取り下げをした申請行の {@code reviewer_id} を NULL にする
     * （CMP-261207-0834 検分 P2）。作者が自分で取り下げた行は {@code reviewer_id} に作者本人が入るため、
     * {@link #anonymizeApplicant} だけでは本人を特定できてしまう。審査者として操作した管理者の退会も同じく紐付けを断つ
     * （CLAUDE.md DB 設計の原則 4「投稿・履歴は本人との紐付けを断って残す」）。ほかの列は変えない。冪等。
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE BlogPostPublicationRequestEntity r SET r.reviewerId = NULL WHERE r.reviewerId = :reviewerId")
    int anonymizeReviewer(@Param("reviewerId") Long reviewerId);
}
