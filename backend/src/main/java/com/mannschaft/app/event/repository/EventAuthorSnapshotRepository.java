package com.mannschaft.app.event.repository;

import com.mannschaft.app.event.entity.EventEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 退会強匿名化専用のイベント更新リポジトリ（CMP-261217-1530）。
 *
 * <p>生 SQL を持つため、時刻ゲッター（{@code getEndAt()} 等）を持つ射影を含む {@link EventRepository} とは
 * 別ファイルに分ける（{@code RawSqlTimeColumnGuardTest} は生 SQL を持つクラス内の時刻ゲッターをバインド値化の疑いとして数える。
 * 本クエリは時刻を一切バインドしない）。</p>
 */
public interface EventAuthorSnapshotRepository extends JpaRepository<EventEntity, Long> {

    /**
     * 本人が作成したイベントの本名スナップショットを固定文字列へ上書きする（論理削除行も対象）。
     * ネイティブクエリで @SQLRestriction を回避し、updated_at・version は変えない。作成者 ID は孤児 ID のまま残す。
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE events SET author_real_name_snapshot = :label, updated_at = updated_at "
            + "WHERE created_by = :userId AND author_real_name_snapshot IS NOT NULL", nativeQuery = true)
    int anonymizeAuthorRealNameSnapshot(@Param("userId") Long userId, @Param("label") String label);
}
