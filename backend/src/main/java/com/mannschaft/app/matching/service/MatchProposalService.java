package com.mannschaft.app.matching.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.matching.CancellationType;
import com.mannschaft.app.matching.MatchProposalStatus;
import com.mannschaft.app.matching.MatchRequestStatus;
import com.mannschaft.app.matching.MatchingErrorCode;
import com.mannschaft.app.matching.dto.AcceptProposalRequest;
import com.mannschaft.app.matching.dto.AcceptProposalResponse;
import com.mannschaft.app.matching.dto.AgreeCancelResponse;
import com.mannschaft.app.matching.dto.CancelProposalRequest;
import com.mannschaft.app.matching.dto.CancellationResponse;
import com.mannschaft.app.matching.dto.CancellationSummaryResponse;
import com.mannschaft.app.matching.dto.CreateProposalRequest;
import com.mannschaft.app.matching.dto.ProposalCreateResponse;
import com.mannschaft.app.matching.dto.ProposalResponse;
import com.mannschaft.app.matching.dto.ProposalStatusResponse;
import com.mannschaft.app.matching.dto.ProposedDateResponse;
import com.mannschaft.app.matching.entity.MatchProposalDateEntity;
import com.mannschaft.app.matching.entity.MatchProposalEntity;
import com.mannschaft.app.matching.entity.MatchRequestEntity;
import com.mannschaft.app.matching.mapper.MatchingMapper;
import com.mannschaft.app.matching.repository.MatchProposalDateRepository;
import com.mannschaft.app.matching.repository.MatchProposalRepository;
import com.mannschaft.app.matching.repository.MatchRequestRepository;
import com.mannschaft.app.matching.repository.NgTeamRepository;
import com.mannschaft.app.matching.service.MatchProposalCancellationWriter.Context;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 応募サービス。応募のCRUD・承諾・拒否・取り下げ・キャンセルを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MatchProposalService {

    private static final int MAX_PROPOSED_DATES = 5;
    private static final int REVIEW_RETENTION_YEARS = 2;

    private final MatchProposalRepository proposalRepository;
    private final MatchProposalDateRepository proposalDateRepository;
    private final MatchRequestRepository requestRepository;
    private final NgTeamRepository ngTeamRepository;
    private final MatchingMapper matchingMapper;
    private final AccessControlService accessControlService;
    /** 応募の閲覧・応募者一覧に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final MatchProposalCancellationWriter cancellationWriter;

    /**
     * 募集への応募を作成する。
     */
    @Transactional
    public ProposalCreateResponse createProposal(Long teamId, Long requestId, CreateProposalRequest request) {
        MatchRequestEntity matchRequest = requestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException(MatchingErrorCode.REQUEST_NOT_FOUND));

        // 自チーム応募チェック
        if (matchRequest.getTeamId().equals(teamId)) {
            throw new BusinessException(MatchingErrorCode.SELF_PROPOSAL_NOT_ALLOWED);
        }

        // OPENチェック
        if (matchRequest.getStatus() != MatchRequestStatus.OPEN) {
            throw new BusinessException(MatchingErrorCode.REQUEST_NOT_OPEN);
        }

        // 期限切れチェック
        if (matchRequest.getExpiresAt() != null && matchRequest.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BusinessException(MatchingErrorCode.REQUEST_NOT_OPEN);
        }

        // NGチームチェック（双方向）
        List<Long> blockedIds = ngTeamRepository.findBidirectionalBlockedTeamIds(teamId);
        if (blockedIds.contains(matchRequest.getTeamId())) {
            throw new BusinessException(MatchingErrorCode.NG_TEAM_BLOCKED);
        }

        // 重複応募チェック
        if (proposalRepository.existsByRequestIdAndProposingTeamId(requestId, teamId)) {
            throw new BusinessException(MatchingErrorCode.DUPLICATE_PROPOSAL);
        }

        // 日程候補数チェック
        if (request.getProposedDates() != null && request.getProposedDates().size() > MAX_PROPOSED_DATES) {
            throw new BusinessException(MatchingErrorCode.TOO_MANY_PROPOSED_DATES);
        }

        MatchProposalEntity proposal = MatchProposalEntity.builder()
                .requestId(requestId)
                .proposingTeamId(teamId)
                .message(request.getMessage())
                .proposedVenue(request.getProposedVenue())
                .build();

        MatchProposalEntity saved = proposalRepository.save(proposal);

        // 日程候補の保存
        if (request.getProposedDates() != null) {
            for (var dateReq : request.getProposedDates()) {
                MatchProposalDateEntity dateEntity = MatchProposalDateEntity.builder()
                        .proposalId(saved.getId())
                        .proposedDate(dateReq.getDate())
                        .proposedTimeFrom(dateReq.getTimeFrom())
                        .proposedTimeTo(dateReq.getTimeTo())
                        .build();
                proposalDateRepository.save(dateEntity);
            }
        }

        // 応募数インクリメント
        matchRequest.incrementProposalCount();
        requestRepository.save(matchRequest);

        log.info("応募作成: teamId={}, requestId={}, proposalId={}", teamId, requestId, saved.getId());
        return new ProposalCreateResponse(saved.getId(), requestId, saved.getStatus().name());
    }

    /**
     * 募集への応募一覧を取得する。
     */
    @Transactional(readOnly = true)
    public Page<ProposalResponse> listProposals(Long requestId, Long currentUserId, Pageable pageable) {
        MatchRequestEntity matchRequest = requestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException(MatchingErrorCode.REQUEST_NOT_FOUND));

        // 応募者一覧は募集を出したチームの私的情報。所属者（SYSTEM_ADMIN 含む）のみ閲覧可。
        // 非所属は募集不在時（MATCHING_001）と同じ 404 で応答し、募集IDの実在を秘匿する（存在オラクル封じ）。
        // 非公開チーム（MEMBERS_AND_ABOVE）では正式メンバー未満（在籍サポーター等）も非所属と同じ応答にする（共通の門）。
        if (!accessControlService.isSystemAdmin(currentUserId)
                && !scopeContentAccessGate.canAccessScopeContent(currentUserId, matchRequest.getTeamId(), "TEAM")) {
            throw new BusinessException(MatchingErrorCode.INSUFFICIENT_PERMISSION);
        }

        Page<MatchProposalEntity> page = proposalRepository.findByRequestIdOrderByCreatedAtDesc(requestId, pageable);
        return page.map(this::toProposalResponse);
    }

    /**
     * 自チームの応募一覧を取得する。
     */
    @Transactional(readOnly = true)
    public Page<ProposalResponse> listTeamProposals(Long teamId, String statusStr, Pageable pageable) {
        Page<MatchProposalEntity> page;
        if (statusStr != null) {
            MatchProposalStatus status = MatchProposalStatus.valueOf(statusStr);
            page = proposalRepository.findByProposingTeamIdAndStatusOrderByCreatedAtDesc(teamId, status, pageable);
        } else {
            page = proposalRepository.findByProposingTeamIdOrderByCreatedAtDesc(teamId, pageable);
        }
        return page.map(this::toProposalResponse);
    }

    /**
     * 応募を承諾する（マッチング成立）。
     */
    @Transactional
    public AcceptProposalResponse acceptProposal(Long proposalId, Long actorUserId, AcceptProposalRequest request) {
        MatchProposalEntity proposal = findProposalOrThrow(proposalId);

        // 募集を悲観ロックで取得
        MatchRequestEntity matchRequest = requestRepository.findByIdForUpdate(proposal.getRequestId())
                .orElseThrow(() -> new BusinessException(MatchingErrorCode.REQUEST_NOT_FOUND));

        // 権限チェック（募集チームの管理者/副管理者のみ・userID≠teamID の誤比較を撤廃）
        if (!accessControlService.isAdminOrAbove(actorUserId, matchRequest.getTeamId(), "TEAM")) {
            throw new BusinessException(MatchingErrorCode.INSUFFICIENT_PERMISSION);
        }

        // OPENチェック
        if (matchRequest.getStatus() != MatchRequestStatus.OPEN) {
            throw new BusinessException(MatchingErrorCode.REQUEST_ALREADY_MATCHED);
        }

        // PENDINGチェック
        if (proposal.getStatus() != MatchProposalStatus.PENDING) {
            throw new BusinessException(MatchingErrorCode.INVALID_PROPOSAL_STATUS);
        }

        // 応募を承諾
        proposal.accept();
        proposalRepository.save(proposal);

        // 他のPENDING応募を一括REJECTED
        List<MatchProposalEntity> otherPending = proposalRepository.findByRequestIdAndStatus(
                matchRequest.getId(), MatchProposalStatus.PENDING);
        for (MatchProposalEntity other : otherPending) {
            if (!other.getId().equals(proposalId)) {
                other.reject("別の応募が承諾されました");
                proposalRepository.save(other);
            }
        }

        // 募集をMATCHEDに更新
        matchRequest.markMatched(proposalId);
        requestRepository.save(matchRequest);

        // 選択された日程の設定
        if (request != null && request.getConfirmedDate() != null) {
            List<MatchProposalDateEntity> dates = proposalDateRepository
                    .findByProposalIdOrderByProposedDateAsc(proposalId);
            for (MatchProposalDateEntity dateEntity : dates) {
                if (dateEntity.getProposedDate().equals(request.getConfirmedDate())) {
                    dateEntity.select();
                    proposalDateRepository.save(dateEntity);
                    break;
                }
            }
        }

        boolean scheduleCreated = request != null && request.getConfirmedDate() != null;

        log.info("応募承諾: proposalId={}, requestId={}", proposalId, matchRequest.getId());
        return new AcceptProposalResponse(proposalId, matchRequest.getId(), "ACCEPTED", scheduleCreated);
    }

    /**
     * 応募を拒否する。
     */
    @Transactional
    public ProposalStatusResponse rejectProposal(Long proposalId, Long actorUserId, String statusReason) {
        MatchProposalEntity proposal = findProposalOrThrow(proposalId);
        MatchRequestEntity matchRequest = requestRepository.findById(proposal.getRequestId())
                .orElseThrow(() -> new BusinessException(MatchingErrorCode.REQUEST_NOT_FOUND));

        // 権限チェック（募集チームの管理者/副管理者のみ）
        if (!accessControlService.isAdminOrAbove(actorUserId, matchRequest.getTeamId(), "TEAM")) {
            throw new BusinessException(MatchingErrorCode.INSUFFICIENT_PERMISSION);
        }
        if (proposal.getStatus() != MatchProposalStatus.PENDING) {
            throw new BusinessException(MatchingErrorCode.INVALID_PROPOSAL_STATUS);
        }

        proposal.reject(statusReason);
        proposalRepository.save(proposal);

        log.info("応募拒否: proposalId={}", proposalId);
        return new ProposalStatusResponse(proposalId, "REJECTED");
    }

    /**
     * 応募を取り下げる。
     */
    @Transactional
    public ProposalStatusResponse withdrawProposal(Long proposalId, Long actorUserId, String statusReason) {
        MatchProposalEntity proposal = findProposalOrThrow(proposalId);

        // 権限チェック（応募チームの管理者/副管理者のみ・userID≠teamID の誤比較を撤廃）
        if (!accessControlService.isAdminOrAbove(actorUserId, proposal.getProposingTeamId(), "TEAM")) {
            throw new BusinessException(MatchingErrorCode.INSUFFICIENT_PERMISSION);
        }
        if (proposal.getStatus() != MatchProposalStatus.PENDING) {
            throw new BusinessException(MatchingErrorCode.INVALID_PROPOSAL_STATUS);
        }

        proposal.withdraw(statusReason);
        proposalRepository.save(proposal);

        // 応募数デクリメント
        MatchRequestEntity matchRequest = requestRepository.findById(proposal.getRequestId())
                .orElseThrow(() -> new BusinessException(MatchingErrorCode.REQUEST_NOT_FOUND));
        matchRequest.decrementProposalCount();
        requestRepository.save(matchRequest);

        log.info("応募取り下げ: proposalId={}", proposalId);
        return new ProposalStatusResponse(proposalId, "WITHDRAWN");
    }

    /**
     * マッチング成立後のキャンセルを行う。
     */
    public ProposalStatusResponse cancelProposal(Long proposalId, Long actorUserId, CancelProposalRequest request) {
        MatchProposalEntity proposal = findProposalOrThrow(proposalId);
        ReadAccess read = checkProposalReadAccess(proposal, actorUserId);
        if (proposal.getStatus() != MatchProposalStatus.ACCEPTED) {
            throw new BusinessException(MatchingErrorCode.INVALID_PROPOSAL_STATUS);
        }
        return cancellationWriter.cancel(cancellationContext(proposalId, proposal, actorUserId, read), request);
    }

    /** 合意承認の閲覧・変更権限をmatchingの更新TX外で判定する。 */
    public AgreeCancelResponse agreeCancellation(Long proposalId, Long actorUserId) {
        MatchProposalEntity proposal = findProposalOrThrow(proposalId);
        ReadAccess read = checkProposalReadAccess(proposal, actorUserId);
        if (proposal.getStatus() != MatchProposalStatus.CANCELLED) {
            throw new BusinessException(MatchingErrorCode.INVALID_PROPOSAL_STATUS);
        }
        if (proposal.getCancellationType() != CancellationType.MUTUAL_PENDING) {
            throw new BusinessException(MatchingErrorCode.INVALID_CANCELLATION_TYPE);
        }
        return cancellationWriter.agree(cancellationContext(proposalId, proposal, actorUserId, read));
    }

    private Context cancellationContext(Long proposalId, MatchProposalEntity proposal, Long actorUserId, ReadAccess read) {
        // 独立readerだけ親取得を状態診断後へ遅延する。募集側readerは先の取得を再利用する。
        Optional<MatchRequestEntity> parent = read.independentReader()
                ? requestRepository.findById(proposal.getRequestId()) : read.parent();
        Long requestingTeamId = parent.map(MatchRequestEntity::getTeamId).orElse(null);
        boolean requestingAdmin = requestingTeamId != null
                && accessControlService.isAdminOrAbove(actorUserId, requestingTeamId, "TEAM");
        boolean proposingAdmin = accessControlService.isAdminOrAbove(actorUserId, proposal.getProposingTeamId(), "TEAM");
        Long canceller = proposal.getCancelledByTeamId();
        boolean cancellerAdmin = canceller != null && (canceller.equals(requestingTeamId) ? requestingAdmin
                : canceller.equals(proposal.getProposingTeamId()) ? proposingAdmin
                : accessControlService.isAdminOrAbove(actorUserId, canceller, "TEAM"));
        return new Context(proposalId, proposal.getRequestId(), proposal.getProposingTeamId(), requestingTeamId,
                read.independentReader(), requestingAdmin, proposingAdmin, canceller, cancellerAdmin);
    }

    /**
     * 応募を閲覧できることを確かめる（書込前の閲覧ガード {@link MatchProposalViewAccessGuard} 用。CMP-260821-1027）。
     *
     * <p>取引を持たない。判定はキャンセル・合意承認と同じ {@code checkProposalReadAccess} であり、
     * 閲覧できない者・不在は同一の {@link MatchingErrorCode#PROPOSAL_NOT_FOUND}（404）になる。</p>
     *
     * @param proposalId  応募ID
     * @param actorUserId 操作ユーザーID
     */
    public void assertProposalReadable(Long proposalId, Long actorUserId) {
        checkProposalReadAccess(findProposalOrThrow(proposalId), actorUserId);
    }

    /** readerの由来を保持し、募集親が消えた場合の002と既存診断→001を区別する。 */
    private ReadAccess checkProposalReadAccess(MatchProposalEntity proposal, Long actorUserId) {
        if (accessControlService.isSystemAdmin(actorUserId)
                || canReadTeamSide(actorUserId, proposal.getProposingTeamId())) {
            return new ReadAccess(true, Optional.empty());
        }
        Optional<MatchRequestEntity> parent = requestRepository.findById(proposal.getRequestId());
        if (parent.isPresent() && canReadTeamSide(actorUserId, parent.get().getTeamId())) {
            return new ReadAccess(false, parent);
        }
        throw new BusinessException(MatchingErrorCode.PROPOSAL_NOT_FOUND);
    }

    /**
     * 応募の一方の当事者チームの側として応募の変更・確認ができるか（キャンセル・合意承認・レビュー投稿の前段）。
     *
     * <p>これらは応募の状態やレビュー ID など<b>中身を返さない書き込み</b>（F00 §20.5.1 の checkMembershipForWrite 側）で、
     * 従来どおり ADMIN / DEPUTY_ADMIN（user_roles）または在籍者を通す。在籍の判定は門を通す（非公開チームでは不変条件により
     * 在籍者は正式メンバー以上）。管理者のロールには親チーム上限を AND しない（書き込みは従来の結果を変えない。
     * 中身を返す応募者一覧は {@link #listProposals} が門で上限を課す）。</p>
     */
    private boolean canReadTeamSide(Long actorUserId, Long teamId) {
        if (accessControlService.isAdminOrAbove(actorUserId, teamId, "TEAM")) {
            return true;
        }
        return scopeContentAccessGate.canAccessScopeContent(actorUserId, teamId, "TEAM");
    }

    private record ReadAccess(boolean independentReader, Optional<MatchRequestEntity> parent) { }

    /**
     * チームのキャンセル履歴一覧を取得する。
     */
    @Transactional(readOnly = true)
    public CancellationSummaryResponse getCancellationHistory(Long teamId, Pageable pageable) {
        LocalDateTime since = LocalDateTime.now().minusYears(REVIEW_RETENTION_YEARS);
        long cancelCount = proposalRepository.countCancellationsByTeam(teamId, since);

        Page<MatchProposalEntity> page = proposalRepository.findCancellationsByTeam(teamId, since, pageable);
        List<CancellationResponse> cancellations = new ArrayList<>();
        for (MatchProposalEntity proposal : page.getContent()) {
            MatchRequestEntity request = requestRepository.findById(proposal.getRequestId()).orElse(null);
            String requestTitle = request != null ? request.getTitle() : null;
            cancellations.add(new CancellationResponse(
                    proposal.getId(), requestTitle,
                    proposal.getCancellationType() != null ? proposal.getCancellationType().name() : null,
                    proposal.getStatusReason(), proposal.getUpdatedAt()));
        }

        return new CancellationSummaryResponse(teamId, cancelCount, cancellations);
    }

    /**
     * 応募エンティティを取得する。存在しない場合は例外をスローする。
     */
    MatchProposalEntity findProposalOrThrow(Long id) {
        return proposalRepository.findById(id)
                .orElseThrow(() -> new BusinessException(MatchingErrorCode.PROPOSAL_NOT_FOUND));
    }

    private ProposalResponse toProposalResponse(MatchProposalEntity entity) {
        List<MatchProposalDateEntity> dates = proposalDateRepository
                .findByProposalIdOrderByProposedDateAsc(entity.getId());
        List<ProposedDateResponse> dateResponses = matchingMapper.toProposedDateResponseList(dates);

        return ProposalResponse.builder()
                .id(entity.getId())
                .requestId(entity.getRequestId())
                .proposingTeamId(entity.getProposingTeamId())
                .content(new ProposalResponse.ProposalContentDto(
                        entity.getMessage(), entity.getProposedVenue()))
                .status(new ProposalResponse.ProposalStatusDto(
                        entity.getStatus().name(), entity.getStatusReason(),
                        entity.getCancelledByTeamId(),
                        entity.getCancellationType() != null ? entity.getCancellationType().name() : null,
                        entity.getMutualAgreedAt()))
                .proposedDates(dateResponses)
                .audit(new ProposalResponse.ProposalAuditDto(entity.getCreatedAt(), entity.getUpdatedAt()))
                .build();
    }
}
