package com.mannschaft.app.parking.service;

import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.parking.AllocationMethod;
import com.mannschaft.app.parking.ApplicationSourceType;
import com.mannschaft.app.parking.ApplicationStatus;
import com.mannschaft.app.parking.ParkingApplicationStatus;
import com.mannschaft.app.parking.ParkingErrorCode;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.SpaceType;
import com.mannschaft.app.parking.dto.ApplicationResponse;
import com.mannschaft.app.parking.dto.AssignRequest;
import com.mannschaft.app.parking.dto.CreateApplicationRequest;
import com.mannschaft.app.parking.dto.RejectApplicationRequest;
import com.mannschaft.app.parking.entity.ParkingApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSpaceEntity;
import com.mannschaft.app.parking.event.ParkingApplicationDecidedEvent;
import com.mannschaft.app.parking.repository.ParkingApplicationRepository;
import com.mannschaft.app.parking.repository.ParkingSpaceRepository;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.entity.ProxyInputRecordEntity;
import com.mannschaft.app.proxy.repository.ProxyInputRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.List;

/**
 * 区画申請サービス。申請・承認・拒否・抽選を担当する。
 *
 * <p>認可根治戦役 Wave2 トランシェ2B: approve/reject/cancel/executeLottery は
 * これまで {@code findById} でテナント串刺し取得していた（他スコープの申請を承認/拒否/キャンセル/抽選できるBOLA）。
 * 対象の {@link ParkingApplicationEntity#getSpaceId()} から区画を scope 込みで fetch し、
 * entity 由来の scopeType/scopeId で {@code checkAdminOrAbove} を敷設した。
 * cancel のみ申請者本人によるセルフキャンセルを許容する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ParkingApplicationService {

    private final ParkingApplicationRepository applicationRepository;
    private final ParkingSpaceRepository spaceRepository;
    private final ParkingMapper parkingMapper;
    private final ProxyInputContext proxyInputContext;
    private final ProxyInputRecordRepository proxyInputRecordRepository;
    private final AccessControlService accessControlService;

    private final ParkingAssignmentWriter assignmentWriter;
    private final UserRowLockService userRowLockService;
    private final ParkingApplicationResponses responses;
    private final DomainEventPublisher eventPublisher;
    private final Clock wallClock;

    private static final List<ParkingApplicationStatus> UNDECIDED =
            List.of(ParkingApplicationStatus.PENDING, ParkingApplicationStatus.LOTTERY_PENDING);
    private static final SecureRandom LOTTERY_RANDOM = new SecureRandom();
    private static final Comparator<ParkingApplicationEntity> LOTTERY_ORDER =
            Comparator.comparing(ParkingApplicationEntity::getPriority).reversed()
                    .thenComparing(ParkingApplicationEntity::getLotteryNumber)
                    .thenComparing(ParkingApplicationEntity::getCreatedAt)
                    .thenComparing(ParkingApplicationEntity::getId);
    private static final String MANAGE_PARKING = ParkingApplicationAccessPolicy.MANAGE_PARKING;

    /**
     * 申請一覧をページング取得する。
     *
     * <p>CMP-260930-0233: 全件閲覧できるのは ADMIN または MANAGE_PARKING 保有者のみ
     * （判定は D-3T 回避のため入口で {@link ParkingApplicationAccessPolicy#canViewAll} が行い、結果を {@code viewAll} で受ける）。
     * それ以外（一般メンバー・権限なし DEPUTY_ADMIN 等）は DB で本人（user_id）に絞るため、
     * {@code meta.total}/{@code totalPages} も絞り込み後の件数になる（他人の申請数が漏れない）。
     * 呼び出し側（Controller）は事前にスコープ所属（{@code requireScopeMember}）を検証すること。</p>
     *
     * @param viewAll 全件閲覧可か（false は本人分のみ）
     * @param status 申請状態（未指定は null）。未定義値は 400（COMMON_001）
     */
    public Page<ApplicationResponse> list(String scopeType, Long scopeId, Long actorUserId,
                                          boolean viewAll, String status, Pageable pageable) {
        ParkingApplicationStatus statusFilter = status == null
                ? null : EnumInputParser.parse(ParkingApplicationStatus.class, status, "status");
        List<Long> spaceIds = spaceRepository.findByScopeTypeAndScopeId(scopeType, scopeId, Pageable.unpaged())
                .map(ParkingSpaceEntity::getId).getContent();
        if (spaceIds.isEmpty()) {
            return Page.empty(pageable);
        }
        Page<ParkingApplicationEntity> page;
        if (viewAll && statusFilter == ParkingApplicationStatus.LOTTERY_PENDING) {
            page = applicationRepository.findLotteryReviewPage(spaceIds, pageable);
        } else if (viewAll) {
            page = statusFilter != null
                    ? applicationRepository.findBySpaceIdInAndStatus(spaceIds, statusFilter, pageable)
                    : applicationRepository.findBySpaceIdIn(spaceIds, pageable);
        } else {
            page = statusFilter != null
                    ? applicationRepository.findBySpaceIdInAndUserIdAndStatus(spaceIds, actorUserId, statusFilter, pageable)
                    : applicationRepository.findBySpaceIdInAndUserId(spaceIds, actorUserId, pageable);
        }
        return page.map(responses.forApplications(page.getContent(), Map.of()));
    }

    /**
     * 申請を作成する。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApplicationResponse create(List<Long> spaceIds, Long userId, CreateApplicationRequest request) {
        if (!spaceIds.contains(request.getSpaceId())) {
            throw new BusinessException(ParkingErrorCode.SCOPE_MISMATCH);
        }

        ParkingSpaceEntity space = spaceRepository.findByIdForUpdate(request.getSpaceId())
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SPACE_NOT_FOUND));

        if (space.getSpaceType() == SpaceType.VISITOR || space.getApplicationStatus() != ApplicationStatus.ACCEPTING
                || deadlineReached(space)) {
            throw new BusinessException(ParkingErrorCode.NOT_ACCEPTING_APPLICATIONS);
        }
        assignmentWriter.requireVacant(space);

        if (applicationRepository.existsBySpaceIdAndUserIdAndStatusIn(space.getId(), userId, UNDECIDED)) {
            throw new BusinessException(ParkingErrorCode.APPLICATION_ALREADY_EXISTS);
        }
        requireEligibleApplicant(space, userId);
        assignmentWriter.requireAvailableResources(space, userId, request.getVehicleId(),
                ParkingErrorCode.APPLICATION_MAX_SPACES_EXCEEDED);

        ParkingApplicationEntity entity = ParkingApplicationEntity.builder()
                .spaceId(request.getSpaceId())
                .userId(userId)
                .vehicleId(request.getVehicleId())
                .status(space.getAllocationMethod() == AllocationMethod.LOTTERY
                        ? ParkingApplicationStatus.LOTTERY_PENDING : ParkingApplicationStatus.PENDING)
                .message(request.getMessage())
                .build();
        ParkingApplicationEntity saved = applicationRepository.save(entity);

        // 代理入力の場合: proxy_input_records を作成し、フラグをセット
        if (proxyInputContext.isProxy()) {
            ProxyInputRecordEntity proxyRecord = buildAndSaveProxyInputRecord(
                    "PARKING_APPLICATION", saved.getId());
            saved = applicationRepository.save(saved.toBuilder()
                    .isProxyInput(true)
                    .proxyInputRecordId(proxyRecord.getId())
                    .build());
        }

        log.info("区画申請: spaceId={}, userId={}", request.getSpaceId(), userId);
        return parkingMapper.toApplicationResponse(saved);
    }

    /**
     * 申請を承認する。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApplicationResponse approve(String scopeType, Long scopeId, Long id, Long actorUserId) {
        ParkingSpaceEntity space = lockApplicationSpace(scopeType, scopeId, id);
        accessControlService.checkAdminOrHasPermissionInScope(actorUserId, scopeId, scopeType, MANAGE_PARKING);
        ParkingApplicationEntity application = loadApplication(id);
        requireUndecided(application);

        // 譲渡は掲示の既存確定手順を維持する。
        if (application.getSourceType() == ApplicationSourceType.LISTING) {
            application.approve();
            return parkingMapper.toApplicationResponse(applicationRepository.save(application));
        }

        List<ParkingApplicationEntity> applications = findVacancyCandidates(space.getId());
        Long assignmentId = decideWinner(space, application, applications, actorUserId, false);
        return responses.forApplications(List.of(application), Map.of(id, assignmentId)).apply(application);
    }

    /**
     * 申請を拒否する。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApplicationResponse reject(String scopeType, Long scopeId, Long id, RejectApplicationRequest request, Long actorUserId) {
        ParkingSpaceEntity space = lockApplicationSpace(scopeType, scopeId, id);
        accessControlService.checkAdminOrHasPermissionInScope(actorUserId, scopeId, scopeType, MANAGE_PARKING);
        ParkingApplicationEntity entity = loadApplication(id);
        requireUndecided(entity);
        entity.reject(ParkingApplicationResponses.storeManualReason(request.getRejectionReason()));
        ParkingApplicationEntity saved = applicationRepository.save(entity);
        publishDecision(space, entity, ParkingApplicationDecidedEvent.Outcome.REJECTED, actorUserId);
        log.info("申請拒否: id={}", id);
        return responses.toResponse(saved);
    }

    /**
     * 申請をキャンセルする（申請者本人のみ。CMP-260930-0233 マスター裁定で ADMIN 例外を廃止）。
     * 他人の申請は 403（COMMON_002）。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void cancel(String scopeType, Long scopeId, Long id, Long actorUserId) {
        lockApplicationSpace(scopeType, scopeId, id);
        ParkingApplicationEntity entity = loadApplication(id);
        if (!entity.getUserId().equals(actorUserId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        requireUndecided(entity);
        entity.cancel();
        applicationRepository.save(entity);
        log.info("申請キャンセル: id={}", id);
    }

    /**
     * 抽選を実行する。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ApplicationResponse> executeLottery(String scopeType, Long scopeId, Long spaceId, Long actorUserId) {
        ParkingSpaceEntity space = spaceRepository.findScopedForUpdate(spaceId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SPACE_NOT_FOUND));
        accessControlService.checkAdminOrHasPermissionInScope(
                actorUserId, space.getScopeId(), space.getScopeType(), MANAGE_PARKING);
        assignmentWriter.requireVacant(space);
        if (space.getSpaceType() == SpaceType.VISITOR || space.getAllocationMethod() != AllocationMethod.LOTTERY
                || (space.getApplicationStatus() != ApplicationStatus.LOTTERY_CLOSED
                && !(space.getApplicationStatus() == ApplicationStatus.ACCEPTING && deadlineReached(space)))) {
            throw new BusinessException(ParkingErrorCode.LOTTERY_NOT_READY);
        }

        List<ParkingApplicationEntity> candidates = findVacancyCandidates(spaceId);
        if (candidates.size() < 2) {
            throw new BusinessException(ParkingErrorCode.NO_LOTTERY_CANDIDATES);
        }

        candidates.forEach(application -> application.markLotteryPending(LOTTERY_RANDOM.nextInt(1, 10_001)));
        List<ParkingApplicationEntity> ranked = candidates.stream().sorted(LOTTERY_ORDER).toList();
        ParkingApplicationEntity winner = ranked.getFirst();
        Long assignmentId = decideWinner(space, winner, ranked, actorUserId, true);
        var toResponse = responses.forApplications(ranked, Map.of(winner.getId(), assignmentId));
        return ranked.stream().map(toResponse).toList();
    }

    private Long decideWinner(ParkingSpaceEntity space, ParkingApplicationEntity winner,
                              List<ParkingApplicationEntity> candidates, Long actorUserId, boolean lottery) {
        if (space.getSpaceType() == SpaceType.VISITOR) {
            throw new BusinessException(ParkingErrorCode.NOT_ACCEPTING_APPLICATIONS);
        }
        requireEligibleApplicant(space, winner.getUserId());
        Long assignmentId = assignmentWriter.assign(space,
                new AssignRequest(winner.getUserId(), winner.getVehicleId(), null, null), actorUserId,
                ParkingErrorCode.APPLICATION_MAX_SPACES_EXCEEDED).getId();
        winner.approve();
        publishDecision(space, winner, lottery ? ParkingApplicationDecidedEvent.Outcome.LOTTERY_WON
                : ParkingApplicationDecidedEvent.Outcome.APPROVED, actorUserId);
        for (ParkingApplicationEntity candidate : candidates) {
            if (!candidate.getId().equals(winner.getId())) {
                candidate.reject(lottery ? ParkingApplicationResponses.LOTTERY_LOST
                        : ParkingApplicationResponses.OTHER_APPROVED);
                publishDecision(space, candidate, lottery ? ParkingApplicationDecidedEvent.Outcome.LOTTERY_LOST
                        : ParkingApplicationDecidedEvent.Outcome.REJECTED, actorUserId);
            }
        }
        log.info("駐車場申請確定: spaceId={}, applicationId={}, lottery={}", space.getId(), winner.getId(), lottery);
        return assignmentId;
    }

    private boolean deadlineReached(ParkingSpaceEntity space) {
        return space.getApplicationDeadline() != null
                && !LocalDateTime.now(wallClock).isBefore(space.getApplicationDeadline());
    }

    private void requireEligibleApplicant(ParkingSpaceEntity space, Long applicantId) {
        if (userRowLockService.lock(applicantId) != UserRowLockService.UserState.ACTIVE) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        accessControlService.checkRegularMemberOrAbove(applicantId, space.getScopeId(), space.getScopeType());
    }

    private void requireUndecided(ParkingApplicationEntity application) {
        if (!UNDECIDED.contains(application.getStatus())) {
            throw new BusinessException(ParkingErrorCode.INVALID_APPLICATION_STATUS);
        }
    }

    private List<ParkingApplicationEntity> findVacancyCandidates(Long spaceId) {
        return applicationRepository.findBySpaceIdAndSourceTypeAndStatusIn(
                spaceId, ApplicationSourceType.VACANCY, UNDECIDED);
    }

    private ParkingSpaceEntity lockApplicationSpace(String scopeType, Long scopeId, Long id) {
        Long spaceId = applicationRepository.findSpaceIdById(id)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.APPLICATION_NOT_FOUND));
        return spaceRepository.findScopedForUpdate(spaceId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.APPLICATION_NOT_FOUND));
    }

    private ParkingApplicationEntity loadApplication(Long id) {
        return applicationRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.APPLICATION_NOT_FOUND));
    }

    private void publishDecision(ParkingSpaceEntity space, ParkingApplicationEntity application,
                                 ParkingApplicationDecidedEvent.Outcome outcome, Long actorId) {
        eventPublisher.publish(new ParkingApplicationDecidedEvent(space.getScopeType(), space.getScopeId(),
                application.getId(), application.getUserId(), actorId, outcome, LocalDateTime.now(wallClock)));
    }

    /**
     * 代理入力記録を作成して保存する（冪等性チェックあり）。
     *
     * @param targetEntityType 対象エンティティ種別
     * @param targetEntityId   対象エンティティID
     * @return 保存済み代理入力記録エンティティ
     */
    private ProxyInputRecordEntity buildAndSaveProxyInputRecord(String targetEntityType, Long targetEntityId) {
        Long proxyUserId = SecurityUtils.getCurrentUserIdOrNull();
        // 冪等性チェック（紙運用での二重登録防止）
        return proxyInputRecordRepository.findByProxyInputConsentIdAndTargetEntityTypeAndTargetEntityId(
                proxyInputContext.getConsentId(), targetEntityType, targetEntityId)
                .orElseGet(() -> proxyInputRecordRepository.save(
                        ProxyInputRecordEntity.builder()
                                .proxyInputConsentId(proxyInputContext.getConsentId())
                                .subjectUserId(proxyInputContext.getSubjectUserId())
                                .proxyUserId(proxyUserId)
                                .featureScope("PARKING_APPLICATION")
                                .targetEntityType(targetEntityType)
                                .targetEntityId(targetEntityId)
                                .inputSource(ProxyInputRecordEntity.InputSource.valueOf(
                                        proxyInputContext.getInputSource()))
                                .originalStorageLocation(proxyInputContext.getOriginalStorageLocation())
                                .build()));
    }
}
