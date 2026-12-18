package com.mannschaft.app.publicview.repository;

import com.mannschaft.app.publicview.entity.TeamNameDisclosureChangeLogEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/**
 * チーム名前開示モード変更履歴リポジトリ。
 *
 * <p>F19.1 Phase 2: チームの {@code supporter_name_disclosure} 変更履歴を管理する。
 * UI での「過去 1 年の切替履歴表示」や監査目的で使用する。</p>
 */
public interface TeamNameDisclosureChangeLogRepository extends JpaRepository<TeamNameDisclosureChangeLogEntity, UUID> {

    /**
     * 指定チームの変更履歴を変更日時の降順で取得する。
     *
     * @param teamId チーム ID
     * @return 変更履歴リスト（降順）
     */
    List<TeamNameDisclosureChangeLogEntity> findByTeamIdOrderByChangedAtDesc(Long teamId);

    /**
     * 退会の確定（強匿名化）で、その利用者が切り替えた履歴の {@code changed_by} を NULL にする。冪等。
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE team_name_disclosure_change_logs SET changed_by = NULL WHERE changed_by = :userId", nativeQuery = true)
    int anonymizeChangedBy(@Param("userId") Long userId);
}
