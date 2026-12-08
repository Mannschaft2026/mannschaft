package com.mannschaft.app.queue.repository;

import com.mannschaft.app.queue.QueueScopeType;
import com.mannschaft.app.queue.entity.QueueSettingsEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/**
 * 順番待ち設定リポジトリ。
 */
public interface QueueSettingsRepository extends JpaRepository<QueueSettingsEntity, Long> {

    /**
     * スコープ指定で設定を取得する。
     */
    Optional<QueueSettingsEntity> findByScopeTypeAndScopeId(
            QueueScopeType scopeType, Long scopeId);

    /**
     * 既定値の設定行を、無ければ作成する（upsert）。同一スコープへの同時作成が重なっても、
     * 一意制約（uq_qset_scope）違反にならず既存行を残す（INSERT ... ON DUPLICATE KEY UPDATE）。
     * 既定値はエンティティの既定値と同じ（DB の列既定値に頼らず明示する）。
     *
     * @return 作成した行数（既に存在すれば 0）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query(value = "INSERT INTO queue_settings (scope_type, scope_id, no_show_timeout_minutes, "
            + "no_show_penalty_enabled, no_show_penalty_threshold, no_show_penalty_days, "
            + "max_active_tickets_per_user, allow_guest_queue, almost_ready_threshold, "
            + "hold_extension_minutes, auto_adjust_service_minutes, display_board_public, created_at, updated_at) "
            + "SELECT :scopeType, :scopeId, 5, 0, 3, 14, 1, 1, 3, 5, 0, 0, UTC_TIMESTAMP(), UTC_TIMESTAMP() FROM DUAL "
            + "WHERE NOT EXISTS (SELECT 1 FROM queue_settings WHERE scope_type = :scopeType AND scope_id = :scopeId) "
            + "ON DUPLICATE KEY UPDATE scope_id = scope_id", nativeQuery = true)
    int insertDefaultIfAbsent(@Param("scopeType") String scopeType, @Param("scopeId") Long scopeId);
}
