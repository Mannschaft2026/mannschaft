package com.mannschaft.app.admin.repository;

import com.mannschaft.app.admin.entity.MaintenanceModeStateEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;
import java.util.UUID;

/**
 * 稼働モードの状態（1行）のリポジトリ。
 */
public interface MaintenanceModeStateRepository extends JpaRepository<MaintenanceModeStateEntity, UUID> {

    /** 切替のためにロックして読む。手動操作とバッチの競合をここで直列化する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT state FROM MaintenanceModeStateEntity state WHERE state.singletonKey = 1")
    Optional<MaintenanceModeStateEntity> lockSingleton();

    /** 参照のためにロックせず読む。 */
    @Query("SELECT state FROM MaintenanceModeStateEntity state WHERE state.singletonKey = 1")
    Optional<MaintenanceModeStateEntity> findSingleton();
}
