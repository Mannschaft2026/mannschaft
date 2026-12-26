package com.mannschaft.app.residencestatus.repository;

import com.mannschaft.app.common.repository.AbstractTenantAwareRepository;
import com.mannschaft.app.residencestatus.entity.MonitoringCommitteeVisit;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * F09.16 見守り委員訪問記録 リポジトリ。
 */
public interface MonitoringCommitteeVisitRepository
        extends AbstractTenantAwareRepository<MonitoringCommitteeVisit, UUID> {

    /** 委員会の訪問記録（直近順）。 */
    List<MonitoringCommitteeVisit> findByCommitteeIdAndDeletedAtIsNullOrderByVisitedAtDesc(Long committeeId);

    /** 訪問対象ユーザーの訪問履歴（直近順）。 */
    List<MonitoringCommitteeVisit> findBySubjectUserIdAndDeletedAtIsNullOrderByVisitedAtDesc(Long subjectUserId);

    /** 居住者の訪問履歴（直近順）。 */
    List<MonitoringCommitteeVisit> findByResidentRegistryIdAndDeletedAtIsNullOrderByVisitedAtDesc(
            Long residentRegistryId);

    /** 訪問者（WATCHER）の自身の訪問履歴（24h 以内更新可否判定にも使用）。 */
    List<MonitoringCommitteeVisit> findByVisitorUserIdAndDeletedAtIsNullOrderByVisitedAtDesc(Long visitorUserId);

    /**
     * 訪問者（WATCHER）の組織スコープ付き訪問履歴（直近順）。
     * S4-A: getVisitsByWatcher() で使用する。
     */
    List<MonitoringCommitteeVisit> findByVisitorUserIdAndOrganizationIdAndDeletedAtIsNullOrderByVisitedAtDesc(
            Long visitorUserId, Long organizationId);

    /**
     * 同じ組織・居住者・訪問者・訪問日時の記録を排他ロック付きで読む（重複登録の防止用）。
     *
     * <p>ロック付きの読み取りなので最新のコミット済みの行が見える。該当行が無いときも、REPEATABLE READ では
     * 走査した索引の隙間がロックされ、別の取引はそこへ挿入できない。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT v FROM MonitoringCommitteeVisit v WHERE v.organizationId = :organizationId "
            + "AND v.residentRegistryId = :residentRegistryId AND v.visitorUserId = :visitorUserId "
            + "AND v.visitedAt = :visitedAt AND v.deletedAt IS NULL")
    List<MonitoringCommitteeVisit> findSameVisitForUpdate(
            @Param("organizationId") Long organizationId,
            @Param("residentRegistryId") Long residentRegistryId,
            @Param("visitorUserId") Long visitorUserId,
            @Param("visitedAt") LocalDateTime visitedAt);
}
