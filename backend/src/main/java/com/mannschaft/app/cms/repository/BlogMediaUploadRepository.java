package com.mannschaft.app.cms.repository;

import com.mannschaft.app.cms.entity.BlogMediaUploadEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * ブログメディアアップロードリポジトリ。
 * 画像・動画の両方を管理する（旧: BlogImageUploadRepository）。
 */
@Repository
public interface BlogMediaUploadRepository extends JpaRepository<BlogMediaUploadEntity, Long> {

    /** 記事に紐付くメディア一覧取得。 */
    List<BlogMediaUploadEntity> findByBlogPostId(Long blogPostId);

    /** R2 キーで検索。 */
    Optional<BlogMediaUploadEntity> findByS3Key(String s3Key);

    /** 単発PUTの完了確認を直列化し、使用量の二重計上を防ぐ。 */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM BlogMediaUploadEntity m WHERE m.id = :id")
    Optional<BlogMediaUploadEntity> findByIdForUploadCompletion(@Param("id") Long id);

    /**
     * R2 キーの一括検索（本文メディアの台帳照合用）。
     *
     * <p>{@code BlogBodyMediaResolver} が「本文に書かれた r2Key が実在するアップロードか」を
     * 検証する際に使う。本文 1 件につき 1 クエリで済ませるため、キーごとの
     * {@link #findByS3Key} ループ呼びを避けること。</p>
     */
    List<BlogMediaUploadEntity> findByS3KeyIn(Collection<String> s3Keys);

    /** draftを別記事へ同時に紐付ける競合を行ロックで直列化する。 */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM BlogMediaUploadEntity m WHERE m.s3Key IN :keys")
    List<BlogMediaUploadEntity> findForPostBinding(@Param("keys") Collection<String> keys);

    /**
     * 孤立メディアのクリーンアップ用。
     * blog_post_id IS NULL かつ created_at が cutoff より古いレコードを返す。
     *
     * <p>掲載申請が固定しているキー（{@code blog_post_publication_request_media}）は除く（CMP-261207-0834）。
     * 申請後に作者が個人側の本文から画像を外しても、審査中のスナップショットの画像を消さないため。</p>
     */
    @Query("SELECT m FROM BlogMediaUploadEntity m WHERE m.createdAt < :cutoff "
            + "AND (m.blogPostId IS NULL OR (m.mediaType = 'IMAGE' AND m.processingStatus = 'UPLOADING')) "
            + "AND NOT EXISTS (SELECT 1 FROM BlogPostPublicationRequestMediaEntity pm WHERE pm.s3Key = m.s3Key)")
    List<BlogMediaUploadEntity> findByBlogPostIdIsNullAndCreatedAtBefore(@Param("cutoff") LocalDateTime cutoff);

    /**
     * 孤立メディア 1 件を条件付きで物理削除し、実際に削除できた行数を返す（クリーンアップバッチ用）。
     *
     * <p>削除条件に {@code blog_post_id IS NULL} を含めるため、<b>行を確保できた実行だけが 1 を受け取る</b>。
     * クリーンアップバッチはこの戻り値が 1 のときに限りストレージ使用量を減算する。
     * 使用量更新は read-modify-write であり、同じ行を 2 つの実行が処理すると同じ容量が 2 回引かれて
     * {@code used_bytes} が過少になるが、条件付き DELETE は行ロックで直列化されるため
     * 2 回目以降は必ず 0 行となり、この二重減算が構造的に起こらない。</p>
     *
     * <p>選定の後・削除の直前に掲載申請が固定したキーも消さないよう、削除条件にも「固定表に無い」を含める
     * （CMP-261207-0834）。</p>
     *
     * @param id 対象メディアID
     * @return 実際に削除できた行数（0 なら他の実行が処理済み）
     */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM BlogMediaUploadEntity m WHERE m.id = :id AND m.blogPostId IS NULL "
            + "AND NOT EXISTS (SELECT 1 FROM BlogPostPublicationRequestMediaEntity pm WHERE pm.s3Key = m.s3Key)")
    int deleteOrphanById(@Param("id") Long id);

    /** 完了処理との競合で READY になった未完了画像を削除しない条件付き claim。 */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM BlogMediaUploadEntity m WHERE m.id = :id "
            + "AND m.mediaType = 'IMAGE' AND m.processingStatus = 'UPLOADING'")
    int deleteUnconfirmedImageById(@Param("id") Long id);

    /**
     * 記事に紐づくメディアの紐付けを一括で外す（CMP-261207-0834。掲載の取り下げ・連動で写しの複製画像を孤立掃除へ回す）。
     * 記事の件数に比例しない 1 本の UPDATE。外れた行は既存の孤立判定（{@code created_at} 基準）で回収され、容量が 1 回だけ減る。
     *
     * @param postIds 記事 ID（空にしないこと）
     * @return 紐付けを外した行数
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE BlogMediaUploadEntity m SET m.blogPostId = NULL WHERE m.blogPostId IN :postIds")
    int unlinkFromPosts(@Param("postIds") Collection<Long> postIds);

    /**
     * 記事に紐づくメディアのうち、残すキー以外の紐付けを外す（CMP-261207-0834。再申請の承認で、新しい本文・カバーに
     * 無い旧版の複製キーを孤立掃除へ回す）。
     *
     * @param postId 記事 ID
     * @param keep   残すキー（空にしないこと。空なら {@link #unlinkFromPosts} を使う）
     * @return 紐付けを外した行数
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE BlogMediaUploadEntity m SET m.blogPostId = NULL WHERE m.blogPostId = :postId "
            + "AND m.s3Key NOT IN :keep")
    int unlinkFromPostExcept(@Param("postId") Long postId, @Param("keep") Collection<String> keep);

    /** 記事内のメディア数カウント（種別別）。 */
    int countByBlogPostIdAndMediaType(Long blogPostId, String mediaType);
}
