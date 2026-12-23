package com.mannschaft.app.filesharing.repository;

import com.mannschaft.app.filesharing.entity.SharedFileCommentEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * ファイルコメントリポジトリ。
 */
public interface SharedFileCommentRepository extends JpaRepository<SharedFileCommentEntity, Long> {

    /**
     * ファイルのコメント一覧を取得する。
     */
    List<SharedFileCommentEntity> findByFileIdOrderByCreatedAtAsc(Long fileId);

    /**
     * ファイルのコメント数を取得する。
     */
    long countByFileId(Long fileId);

    /**
     * パスのファイルに付いたコメントだけを引く（CMP-261222-1602。別ファイルの commentId・論理削除済みを不在と同じ扱いにする）。
     */
    Optional<SharedFileCommentEntity> findByIdAndFileId(Long id, Long fileId);
}
