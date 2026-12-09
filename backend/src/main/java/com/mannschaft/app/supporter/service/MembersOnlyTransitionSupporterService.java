package com.mannschaft.app.supporter.service;

import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;

/**
 * 非公開化フローの supporter ドメイン側（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5）。
 *
 * <p>チームの公開範囲を「メンバー限定」へ変えるとき、そのチームの PENDING のサポーター申請を一括で REJECTED にする。
 * supporter ドメインの Repository だけを使い、呼び出し元（team ドメインの {@code TeamVisibilityTransitionFacade}）の
 * トランザクションに参加する。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MembersOnlyTransitionSupporterService {

    private static final String TEAM_SCOPE = "TEAM";

    private final SupporterApplicationRepository applicationRepository;
    /** {@code SupporterApplicationEntity#onUpdate} と同じ JVM 既定ゾーン基準の壁時計（updated_at）。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /** チームの PENDING のサポーター申請数（事前問い合わせの {@code pendingApplicationsToReject}）。 */
    @Transactional(readOnly = true)
    public long countPendingApplications(Long teamId) {
        return applicationRepository.countByScopeTypeAndScopeIdAndStatus(
                TEAM_SCOPE, teamId, SupporterApplicationStatus.PENDING);
    }

    /**
     * チームの PENDING のサポーター申請を一括で REJECTED にする（UPDATE 1 本）。
     *
     * @return 却下した申請数
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int rejectPendingApplications(Long teamId) {
        int rejected = applicationRepository.updateStatusByScope(TEAM_SCOPE, teamId,
                SupporterApplicationStatus.PENDING, SupporterApplicationStatus.REJECTED, LocalDateTime.now(wallClock));
        log.info("非公開化に伴うサポーター申請の一括却下: teamId={}, rejected={}", teamId, rejected);
        return rejected;
    }
}
