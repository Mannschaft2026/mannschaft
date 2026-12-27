package com.mannschaft.app.resident.repository;

import com.mannschaft.app.resident.dto.ResidentDwellingRef;
import com.mannschaft.app.resident.entity.ResidentRegistryEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 居住者台帳リポジトリ。
 */
public interface ResidentRegistryRepository extends JpaRepository<ResidentRegistryEntity, Long> {

    List<ResidentRegistryEntity> findByDwellingUnitIdOrderByIsPrimaryDescMoveInDateAsc(Long dwellingUnitId);

    /** 居室の現居住者（退去日なし）。会員向けの一覧用で、並び順から主居住者や入居順が分からないよう ID 順に返す。 */
    List<ResidentRegistryEntity> findByDwellingUnitIdAndMoveOutDateIsNullOrderByIdAsc(Long dwellingUnitId);

    /** 指定の居室に、指定ユーザーの現居住者（退去日なし）がいるか。1人が複数の居室を持っていてもよい。 */
    boolean existsByDwellingUnitIdAndUserIdAndMoveOutDateIsNull(Long dwellingUnitId, Long userId);

    @Query("SELECT rr FROM ResidentRegistryEntity rr WHERE rr.userId = :userId AND rr.moveOutDate IS NULL")
    Optional<ResidentRegistryEntity> findActiveByUserId(@Param("userId") Long userId);

    @Query("SELECT rr FROM ResidentRegistryEntity rr " +
           "JOIN DwellingUnitEntity du ON rr.dwellingUnitId = du.id " +
           "WHERE rr.userId = :userId AND rr.moveOutDate IS NULL AND du.teamId = :teamId")
    Optional<ResidentRegistryEntity> findActiveByUserIdAndTeamId(
            @Param("userId") Long userId, @Param("teamId") Long teamId);

    @Query("SELECT rr FROM ResidentRegistryEntity rr " +
           "JOIN DwellingUnitEntity du ON rr.dwellingUnitId = du.id " +
           "WHERE rr.userId = :userId AND rr.moveOutDate IS NULL AND du.organizationId = :orgId")
    Optional<ResidentRegistryEntity> findActiveByUserIdAndOrganizationId(
            @Param("userId") Long userId, @Param("orgId") Long orgId);

    /** 組織の住戸（チームの住戸は含まない）に属する居住者の住戸 ID とユーザー ID だけを取り出す。 */
    @Query("SELECT new com.mannschaft.app.resident.dto.ResidentDwellingRef(rr.dwellingUnitId, rr.userId) " +
           "FROM ResidentRegistryEntity rr " +
           "JOIN DwellingUnitEntity du ON rr.dwellingUnitId = du.id " +
           "WHERE rr.id = :residentRegistryId AND rr.deletedAt IS NULL " +
           "AND du.scopeType = 'ORGANIZATION' AND du.organizationId = :orgId AND du.deletedAt IS NULL")
    Optional<ResidentDwellingRef> findDwellingRefInOrganization(
            @Param("residentRegistryId") Long residentRegistryId, @Param("orgId") Long orgId);
}
