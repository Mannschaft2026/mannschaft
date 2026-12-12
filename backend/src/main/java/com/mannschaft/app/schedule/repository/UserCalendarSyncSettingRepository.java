package com.mannschaft.app.schedule.repository;

import com.mannschaft.app.schedule.entity.UserCalendarSyncSettingEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * チーム・組織別カレンダー同期設定リポジトリ。
 */
public interface UserCalendarSyncSettingRepository extends JpaRepository<UserCalendarSyncSettingEntity, Long> {

    /**
     * ユーザーIDで同期設定一覧を取得する。
     */
    List<UserCalendarSyncSettingEntity> findByUserId(Long userId);

    /**
     * ユーザーID・スコープ種別・スコープIDで同期設定を取得する。
     */
    Optional<UserCalendarSyncSettingEntity> findByUserIdAndScopeTypeAndScopeId(Long userId, String scopeType, Long scopeId);

    /**
     * スコープ種別・スコープIDで有効な同期設定一覧を取得する。
     */
    List<UserCalendarSyncSettingEntity> findByScopeTypeAndScopeIdAndIsEnabledTrue(String scopeType, Long scopeId);

    /**
     * ユーザーIDで有効な同期設定一覧を取得する。
     */
    List<UserCalendarSyncSettingEntity> findByUserIdAndIsEnabledTrue(Long userId);

    /**
     * スコープ種別・スコープIDで同期設定を削除する。
     */
    void deleteByScopeTypeAndScopeId(String scopeType, Long scopeId);

    /**
     * 同期設定をUPSERTする。既存レコードがあれば更新、なければ挿入する。
     */
    @Modifying
    @Query(value = "INSERT INTO user_calendar_sync_settings " +
            "(user_id, scope_type, scope_id, is_enabled, created_at, updated_at) " +
            "VALUES (:userId, :scopeType, :scopeId, :isEnabled, NOW(), NOW()) " +
            "ON DUPLICATE KEY UPDATE is_enabled = :isEnabled, updated_at = NOW()",
            nativeQuery = true)
    void upsert(@Param("userId") Long userId,
                @Param("scopeType") String scopeType,
                @Param("scopeId") Long scopeId,
                @Param("isEnabled") boolean isEnabled);

    /** 強匿名化専用。対象利用者の行を論理削除済みも含めて物理削除する。 */
    @Modifying
    @Query(value = "DELETE FROM user_calendar_sync_settings WHERE user_id = :userId", nativeQuery = true)
    int deleteByUserId(@Param("userId") Long userId);

    /**
     * CMP-261124-0159: 退会連動の無効化で、同期設定の行を {@code FOR UPDATE} で取る。再加入後の有効化（{@link #upsert}）と
     * 直列化し、行を取った後に今の在籍を確かめてから無効化する（古い退会の後始末が再加入後の有効化を上書きしない）。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM UserCalendarSyncSettingEntity s WHERE s.userId = :userId AND s.scopeType = :scopeType "
            + "AND s.scopeId = :scopeId")
    Optional<UserCalendarSyncSettingEntity> lockByUserIdAndScope(@Param("userId") Long userId,
                                                                 @Param("scopeType") String scopeType,
                                                                 @Param("scopeId") Long scopeId);
}
