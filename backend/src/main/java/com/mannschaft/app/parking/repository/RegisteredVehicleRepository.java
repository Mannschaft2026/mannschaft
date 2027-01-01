package com.mannschaft.app.parking.repository;

import com.mannschaft.app.parking.entity.RegisteredVehicleEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 登録車両リポジトリ。
 */
public interface RegisteredVehicleRepository extends JpaRepository<RegisteredVehicleEntity, Long> {

    List<RegisteredVehicleEntity> findByUserId(Long userId);

    Optional<RegisteredVehicleEntity> findByIdAndUserId(Long id, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT v FROM RegisteredVehicleEntity v WHERE v.id = :id AND v.userId = :userId")
    Optional<RegisteredVehicleEntity> findOwnedForUpdate(@Param("id") Long id, @Param("userId") Long userId);

    Optional<RegisteredVehicleEntity> findByPlateNumberHash(String plateNumberHash);
}
