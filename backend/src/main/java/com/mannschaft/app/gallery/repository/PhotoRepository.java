package com.mannschaft.app.gallery.repository;

import com.mannschaft.app.gallery.entity.PhotoEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 写真リポジトリ。
 */
public interface PhotoRepository extends JpaRepository<PhotoEntity, Long> {

    /**
     * 写真の行を悲観ロック（SELECT ... FOR UPDATE）で読む。写真を変える処理（削除・サムネイルの付け替え・編集）を直列にする。
     *
     * <p>その写真のエンティティを先に読み込まないこと（読み込み済みのエンティティはこのクエリでも更新されない）。
     * 既定の REPEATABLE READ では、必ずトランザクションの最初の読み取りとして呼ぶこと（先に通常の読み取りをすると、
     * 後続の台帳の読み取りがロック待ちの前の状態を見てしまう）。アルバムの行もロックする処理は、アルバムを先に取る。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PhotoEntity p WHERE p.id = :id")
    Optional<PhotoEntity> findByIdForUpdate(@Param("id") Long id);

    /** 写真の属するアルバムのIDだけを読む（変わらない値。写真のエンティティは読み込まない）。 */
    @Query("SELECT p.albumId FROM PhotoEntity p WHERE p.id = :id")
    Optional<Long> findAlbumIdById(@Param("id") Long id);

    /**
     * アルバム内写真を表示順で取得する。
     */
    Page<PhotoEntity> findByAlbumIdOrderBySortOrder(Long albumId, Pageable pageable);

    /**
     * アルバム内写真を撮影日時順で取得する。
     */
    Page<PhotoEntity> findByAlbumIdOrderByTakenAtDesc(Long albumId, Pageable pageable);

    /**
     * アルバム内の全写真を取得する（一括ダウンロード用）。
     */
    List<PhotoEntity> findByAlbumIdOrderBySortOrder(Long albumId);

    /**
     * アルバム内の指定写真IDの写真を取得する（選択ダウンロード用）。
     */
    List<PhotoEntity> findByAlbumIdAndIdIn(Long albumId, List<Long> ids);

    /**
     * アップロードユーザー別一覧を取得する。
     */
    List<PhotoEntity> findByUploadedByOrderByCreatedAtDesc(Long uploadedBy);

    /**
     * アルバムの合計ファイルサイズを取得する（ストレージクォータ確認用）。
     */
    @Query("SELECT COALESCE(SUM(p.fileSize), 0) FROM PhotoEntity p " +
            "JOIN PhotoAlbumEntity a ON p.albumId = a.id WHERE a.teamId = :teamId")
    long sumFileSizeByTeamId(@Param("teamId") Long teamId);

    /**
     * 組織の合計ファイルサイズを取得する。
     */
    @Query("SELECT COALESCE(SUM(p.fileSize), 0) FROM PhotoEntity p " +
            "JOIN PhotoAlbumEntity a ON p.albumId = a.id WHERE a.organizationId = :organizationId")
    long sumFileSizeByOrganizationId(@Param("organizationId") Long organizationId);

    /**
     * アルバムIDで全写真を削除する。
     */
    void deleteByAlbumId(Long albumId);
}
