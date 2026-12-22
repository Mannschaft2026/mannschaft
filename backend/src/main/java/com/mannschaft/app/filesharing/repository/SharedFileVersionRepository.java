package com.mannschaft.app.filesharing.repository;

import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * ファイルバージョンリポジトリ。
 */
public interface SharedFileVersionRepository extends JpaRepository<SharedFileVersionEntity, Long> {

    /**
     * ファイルの全バージョンを降順で取得する。
     */
    List<SharedFileVersionEntity> findByFileIdOrderByVersionNumberDesc(Long fileId);

    /**
     * ファイルの全バージョンをロックを掛けた読み取り（FOR SHARE）で取得する（CMP-261217-0206 AC-48）。
     *
     * <p>削除（ファイル削除・フォルダ削除）で全版の ACL を解放するときに使う。REPEATABLE READ の素の SELECT は、ファイル・
     * フォルダの行ロックを待つ前に始まったスナップショットを読むので、待つ間にコミットされた版（版の追加・ファイル作成）が
     * 見えず、その ACL が CLAIMED のまま残る。ロックを掛けた読み取りはコミット済みの最新の行を読む。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT v FROM SharedFileVersionEntity v WHERE v.fileId = :fileId ORDER BY v.versionNumber DESC")
    List<SharedFileVersionEntity> findByFileIdForShareOrderByVersionNumberDesc(@Param("fileId") Long fileId);

    /**
     * ファイルの特定バージョンを取得する。
     */
    Optional<SharedFileVersionEntity> findByFileIdAndVersionNumber(Long fileId, Integer versionNumber);

    /**
     * ファイルの最新バージョン番号を取得する。
     */
    Optional<SharedFileVersionEntity> findTopByFileIdOrderByVersionNumberDesc(Long fileId);
}
