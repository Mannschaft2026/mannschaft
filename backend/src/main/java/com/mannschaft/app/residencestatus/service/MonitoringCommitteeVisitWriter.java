package com.mannschaft.app.residencestatus.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.residencestatus.ResidenceStatusErrorCode;
import com.mannschaft.app.residencestatus.entity.MonitoringCommitteeVisit;
import com.mannschaft.app.residencestatus.repository.MonitoringCommitteeVisitRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 訪問記録の登録だけを行う書き込み専用の部品（CMP-261224-1541）。
 *
 * <p>他ドメインの読み取り（権限・居住者・委員会・同意）は {@link MonitoringCommitteeVisitService} が取引の外で済ませ、
 * この取引は自ドメインの表だけに触れる（DB 設計原則 5）。</p>
 */
@Component
@RequiredArgsConstructor
class MonitoringCommitteeVisitWriter {

    private final MonitoringCommitteeVisitRepository visitRepo;

    /**
     * 同じ組織・居住者・訪問者・訪問日時の記録が無いことを確かめて登録する。
     *
     * <p>確認はロック付きの読み取りで行う。該当行が無くても索引の隙間がロックされるので、同じ登録が同時に来ると、
     * 互いに相手の挿入を待って InnoDB がデッドロックを検知し、片方だけが進む。負けた側の取引は全体が取り消され、
     * {@link org.springframework.dao.ConcurrencyFailureException} になる。呼び出し側がやり直すと、先に登録された記録が
     * 見えて重複になる。隙間のロックは REPEATABLE READ でしか効かないため、分離レベルを明示する。</p>
     *
     * @throws BusinessException 同じ記録が既にある場合（MONITORING_VISIT_DUPLICATED）
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public MonitoringCommitteeVisit insertIfAbsent(MonitoringCommitteeVisit visit) {
        if (!visitRepo.findSameVisitForUpdate(visit.getOrganizationId(), visit.getResidentRegistryId(),
                visit.getVisitorUserId(), visit.getVisitedAt()).isEmpty()) {
            throw new BusinessException(ResidenceStatusErrorCode.MONITORING_VISIT_DUPLICATED);
        }
        return visitRepo.saveAndFlush(visit);
    }
}
