package com.mannschaft.app.family.repository;

import com.mannschaft.app.family.entity.CoinTossResultEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * コイントス結果リポジトリ。
 */
public interface CoinTossResultRepository extends JpaRepository<CoinTossResultEntity, Long> {

    @Query("""
            SELECT c FROM CoinTossResultEntity c
            WHERE c.teamId = :teamId
              AND (:cursor IS NULL OR c.id < :cursor)
            ORDER BY c.id DESC
            """)
    List<CoinTossResultEntity> findHistory(
            @Param("teamId") Long teamId,
            @Param("cursor") Long cursor,
            org.springframework.data.domain.Pageable pageable);

    long countByTeamIdAndUserIdAndCreatedAtAfter(Long teamId, Long userId, LocalDateTime after);

    /**
     * 未共有の行だけを共有済みにする。同時に実行されても、1件を返すのは1つの呼び出しだけになる。
     *
     * @return 更新した行数（既に共有済みなら 0）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE CoinTossResultEntity c SET c.sharedToChat = true WHERE c.id = :id AND c.sharedToChat = false")
    int markSharedIfUnshared(@Param("id") Long id);

    /** 共有済みの印を戻す（投稿に失敗したとき用）。 */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE CoinTossResultEntity c SET c.sharedToChat = false WHERE c.id = :id")
    int markUnshared(@Param("id") Long id);

    void deleteByCreatedAtBefore(LocalDateTime threshold);
}
