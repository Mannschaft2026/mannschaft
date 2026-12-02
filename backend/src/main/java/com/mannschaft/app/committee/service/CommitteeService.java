package com.mannschaft.app.committee.service;

import com.mannschaft.app.auth.service.UserRowLockService;

import com.mannschaft.app.committee.dto.CommitteeCreateRequest;
import com.mannschaft.app.committee.dto.CommitteeDetailView;
import com.mannschaft.app.committee.dto.CommitteeLimitedResponse;
import com.mannschaft.app.committee.dto.CommitteeResponse;
import com.mannschaft.app.committee.dto.CommitteeStatusTransitionRequest;
import com.mannschaft.app.committee.dto.CommitteeViewLevel;
import com.mannschaft.app.committee.dto.CommitteeUpdateRequest;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.committee.entity.ConfirmationMode;
import com.mannschaft.app.committee.entity.DistributionScope;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 委員会サービス。委員会の CRUD・ステータス遷移・メンバー管理を提供する。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class CommitteeService {

    private final CommitteeRepository committeeRepository;
    private final CommitteeMemberRepository committeeMemberRepository;
    private final AccessControlService accessControlService;
    private final UserRowLockService userRowLockService;

    /** 委員会メンバーシップ・委員会内ロールに基づく認可判定の一元窓口。 */
    private final CommitteeAccessGuard committeeAccessGuard;

    // ========================================
    // 委員会 CRUD
    // ========================================

    /**
     * 委員会を設立する。
     * 認可: ORG_ADMIN または MANAGE_COMMITTEE 権限保持者。
     */
    @Transactional
    public CommitteeEntity createCommittee(Long organizationId, CommitteeCreateRequest request, Long currentUserId) {
        // 組織離脱と直列化し、離脱済みユーザーを初期委員長として再登録しない。
        userRowLockService.lockAll(request.getInitialChairUserId());
        accessControlService.checkMembership(
                request.getInitialChairUserId(), organizationId, "ORGANIZATION");

        // 認可チェック: ORG_ADMIN または MANAGE_COMMITTEE 権限
        boolean isAdmin = accessControlService.isAdminOrAbove(currentUserId, organizationId, "ORGANIZATION");
        if (!isAdmin) {
            try {
                accessControlService.checkPermission(currentUserId, organizationId, "ORGANIZATION", "MANAGE_COMMITTEE");
            } catch (BusinessException e) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        }

        // 名前重複チェック
        if (committeeRepository.existsByOrganizationIdAndName(organizationId, request.getName())) {
            throw new BusinessException(CommitteeErrorCode.NAME_DUPLICATE);
        }

        // 委員会エンティティを構築して保存
        CommitteeEntity committee = CommitteeEntity.builder()
                .organizationId(organizationId)
                .name(request.getName())
                .description(request.getDescription())
                .purposeTag(request.getPurposeTag())
                .startDate(request.getStartDate())
                .endDate(request.getEndDate())
                .status(CommitteeStatus.DRAFT)
                .visibilityToOrg(request.getVisibilityToOrg() != null
                        ? request.getVisibilityToOrg()
                        : CommitteeVisibility.NAME_ONLY)
                .defaultConfirmationMode(request.getDefaultConfirmationMode() != null
                        ? request.getDefaultConfirmationMode()
                        : ConfirmationMode.OPTIONAL)
                .defaultAnnouncementEnabled(request.getDefaultAnnouncementEnabled() != null
                        ? request.getDefaultAnnouncementEnabled()
                        : true)
                .defaultDistributionScope(request.getDefaultDistributionScope() != null
                        ? request.getDefaultDistributionScope()
                        : DistributionScope.COMMITTEE_ONLY)
                .discloseStatus(Boolean.TRUE.equals(request.getDiscloseStatus()))
                .disclosePeriod(Boolean.TRUE.equals(request.getDisclosePeriod()))
                .disclosePurposeTag(Boolean.TRUE.equals(request.getDisclosePurposeTag()))
                .discloseDescription(Boolean.TRUE.equals(request.getDiscloseDescription()))
                .createdBy(currentUserId)
                .build();
        committeeRepository.save(committee);

        // 初期委員長をメンバーとして追加
        CommitteeMemberEntity chair = CommitteeMemberEntity.builder()
                .committeeId(committee.getId())
                .userId(request.getInitialChairUserId())
                .role(CommitteeRole.CHAIR)
                .joinedAt(LocalDateTime.now())
                .invitedBy(currentUserId)
                .build();
        committeeMemberRepository.save(chair);

        return committee;
    }

    /**
     * 委員会一覧を取得する。
     * 認可: 組織メンバーのみ。HIDDEN委員会は委員会メンバーまたはORG_ADMINのみ表示。
     */
    public Page<CommitteeEntity> listCommittees(Long organizationId, CommitteeStatus statusFilter,
                                                 Long currentUserId, Pageable pageable) {
        // 組織メンバーシップ確認
        accessControlService.checkMembership(currentUserId, organizationId, "ORGANIZATION");

        boolean isAdmin = accessControlService.isAdminOrAbove(currentUserId, organizationId, "ORGANIZATION");
        Pageable stablePageable = withStableCommitteeSort(pageable);

        // ADMIN は従来どおり、委員会への所属を問わず全件表示する。
        if (isAdmin) {
            return statusFilter != null
                    ? committeeRepository.findByOrganizationIdAndStatus(organizationId, statusFilter, stablePageable)
                    : committeeRepository.findByOrganizationId(organizationId, stablePageable);
        }

        // 非ADMINのHIDDEN・草案の可視性はDB内で絞り、ページ内容と総件数を同じ母集団にする。
        return committeeRepository.findVisibleByOrganizationId(
                organizationId, statusFilter, currentUserId, CommitteeVisibility.HIDDEN, stablePageable);
    }

    /**
     * 指定した委員会のうち、ユーザーが現役委員である委員会のロールを 1 クエリでまとめて取得する（一覧の N+1 回避用）。
     * 現役委員でない委員会は結果に含まれない。
     */
    public Map<Long, CommitteeRole> findActiveRoles(Long userId, Collection<Long> committeeIds) {
        if (committeeIds.isEmpty()) {
            return Map.of();
        }
        return committeeMemberRepository.findByUserIdAndCommitteeIdInAndLeftAtIsNull(userId, committeeIds).stream()
                .collect(Collectors.toMap(CommitteeMemberEntity::getCommitteeId,
                        CommitteeMemberEntity::getRole, (first, second) -> first));
    }

    /**
     * 指定した委員会の現役メンバー数を 1 クエリでまとめて取得する（一覧の N+1 回避用）。
     * 現役メンバーがいない委員会は結果に含まれない。
     */
    public Map<Long, Integer> countActiveMembers(Collection<Long> committeeIds) {
        if (committeeIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Integer> counts = new HashMap<>();
        for (Object[] row : committeeMemberRepository.countActiveMembersByCommitteeIds(committeeIds)) {
            counts.put((Long) row[0], ((Number) row[1]).intValue());
        }
        return counts;
    }

    private static boolean isDraft(CommitteeEntity committee) {
        return committee.getStatus() == CommitteeStatus.DRAFT
                || committee.getStatus() == CommitteeStatus.CANCELLED_DRAFT;
    }

    private Pageable withStableCommitteeSort(Pageable pageable) {
        if (pageable.getSort().getOrderFor("id") != null) {
            return pageable;
        }
        Sort stableSort = pageable.getSort().and(Sort.by("id"));
        return pageable.isPaged()
                ? PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), stableSort)
                : Pageable.unpaged(stableSort);
    }

    /**
     * 委員会詳細を閲覧段階に応じた表示（全項目 / 縮小）で取得する。
     *
     * <ul>
     *   <li>HIDDEN・草案（DRAFT / CANCELLED_DRAFT）は、現役委員でも組織 ADMIN / DEPUTY_ADMIN でもない人には
     *       不在 ID と同じ 404（存在漏洩防止）。</li>
     *   <li>ADMIN 以外は親組織への在籍が必須（在籍しない委員も拒否する）。</li>
     *   <li>現役委員または ADMIN は全項目＋myRole、それ以外の組織メンバー（退会済み委員を含む）は縮小表示。</li>
     * </ul>
     */
    public CommitteeDetailView getCommittee(Long committeeId, Long currentUserId) {
        CommitteeEntity committee = getCommitteeOrThrow(committeeId);

        CommitteeRole myRole = getCommitteeRole(committeeId, currentUserId);
        boolean isAdmin = accessControlService.isAdminOrAbove(currentUserId, committee.getOrganizationId(), "ORGANIZATION");

        // HIDDEN・草案は、現役委員でも ADMIN でもない人には 404
        boolean privileged = myRole != null || isAdmin;
        if (!privileged && (CommitteeVisibility.HIDDEN.equals(committee.getVisibilityToOrg()) || isDraft(committee))) {
            throw new BusinessException(CommitteeErrorCode.NOT_FOUND);
        }

        // 親組織に在籍しない人（他組織・組織を離れた委員）にはデータを返さない
        if (!isAdmin) {
            accessControlService.checkMembership(currentUserId, committee.getOrganizationId(), "ORGANIZATION");
        }

        if (CommitteeViewLevel.resolve(isAdmin, myRole) == CommitteeViewLevel.LIMITED) {
            return CommitteeLimitedResponse.of(committee);
        }
        return CommitteeResponse.of(committee).toBuilder().myRole(myRole).build();
    }

    /**
     * 委員会情報を更新する。
     * 認可: CHAIR または VICE_CHAIR。
     */
    @Transactional
    public CommitteeEntity updateCommittee(Long committeeId, CommitteeUpdateRequest request, Long currentUserId) {
        CommitteeEntity committee = getCommitteeOrThrow(committeeId);

        // 認可チェック: CHAIR or VICE_CHAIR
        committeeAccessGuard.requireCommitteeRole(
                committeeId, currentUserId, CommitteeRole.CHAIR, CommitteeRole.VICE_CHAIR);

        // 名前変更時は重複チェック
        if (request.getName() != null && !request.getName().equals(committee.getName())) {
            if (committeeRepository.existsByOrganizationIdAndName(committee.getOrganizationId(), request.getName())) {
                throw new BusinessException(CommitteeErrorCode.NAME_DUPLICATE);
            }
        }

        // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
        // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
        committee.applyUpdate(
                request.getName() != null ? request.getName() : committee.getName(),
                request.getDescription() != null ? request.getDescription() : committee.getDescription(),
                request.getPurposeTag() != null ? request.getPurposeTag() : committee.getPurposeTag(),
                request.getStartDate() != null ? request.getStartDate() : committee.getStartDate(),
                request.getEndDate() != null ? request.getEndDate() : committee.getEndDate(),
                request.getVisibilityToOrg() != null ? request.getVisibilityToOrg() : committee.getVisibilityToOrg(),
                request.getDefaultConfirmationMode() != null
                        ? request.getDefaultConfirmationMode()
                        : committee.getDefaultConfirmationMode(),
                request.getDefaultAnnouncementEnabled() != null
                        ? request.getDefaultAnnouncementEnabled()
                        : committee.isDefaultAnnouncementEnabled(),
                request.getDefaultDistributionScope() != null
                        ? request.getDefaultDistributionScope()
                        : committee.getDefaultDistributionScope()
        );
        committee.applyDisclosure(
                request.getDiscloseStatus() != null ? request.getDiscloseStatus() : committee.isDiscloseStatus(),
                request.getDisclosePeriod() != null ? request.getDisclosePeriod() : committee.isDisclosePeriod(),
                request.getDisclosePurposeTag() != null
                        ? request.getDisclosePurposeTag()
                        : committee.isDisclosePurposeTag(),
                request.getDiscloseDescription() != null
                        ? request.getDiscloseDescription()
                        : committee.isDiscloseDescription());

        return committeeRepository.save(committee);
    }

    /**
     * ステータス遷移を実行する。
     * 認可: CHAIR または ORG_ADMIN。
     * 遷移規則:
     *   ACTIVATE: DRAFT → ACTIVE
     *   CLOSE: ACTIVE → CLOSED
     *   ARCHIVE: CLOSED → ARCHIVED, ACTIVE → ARCHIVED
     *   REOPEN: CLOSED → ACTIVE
     */
    @Transactional
    public CommitteeEntity transitionStatus(Long committeeId, CommitteeStatusTransitionRequest request,
                                             Long currentUserId) {
        CommitteeEntity committee = getCommitteeOrThrow(committeeId);

        // 認可チェック: CHAIR または ORG_ADMIN
        boolean isChair = committeeAccessGuard.hasCommitteeRole(committeeId, currentUserId, CommitteeRole.CHAIR);
        boolean isAdmin = accessControlService.isAdminOrAbove(currentUserId, committee.getOrganizationId(), "ORGANIZATION");
        if (!isChair && !isAdmin) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        CommitteeStatus currentStatus = committee.getStatus();
        String action = request.getAction();
        CommitteeStatus newStatus;
        LocalDateTime newArchivedAt = committee.getArchivedAt();

        switch (action) {
            case "ACTIVATE":
                if (currentStatus != CommitteeStatus.DRAFT) {
                    throw new BusinessException(CommitteeErrorCode.INVALID_STATUS_TRANSITION);
                }
                newStatus = CommitteeStatus.ACTIVE;
                break;
            case "CLOSE":
                if (currentStatus != CommitteeStatus.ACTIVE) {
                    throw new BusinessException(CommitteeErrorCode.INVALID_STATUS_TRANSITION);
                }
                newStatus = CommitteeStatus.CLOSED;
                break;
            case "ARCHIVE":
                if (currentStatus != CommitteeStatus.CLOSED && currentStatus != CommitteeStatus.ACTIVE) {
                    throw new BusinessException(CommitteeErrorCode.INVALID_STATUS_TRANSITION);
                }
                newStatus = CommitteeStatus.ARCHIVED;
                newArchivedAt = LocalDateTime.now();
                break;
            case "REOPEN":
                if (currentStatus != CommitteeStatus.CLOSED) {
                    throw new BusinessException(CommitteeErrorCode.INVALID_STATUS_TRANSITION);
                }
                newStatus = CommitteeStatus.ACTIVE;
                break;
            default:
                throw new BusinessException(CommitteeErrorCode.INVALID_STATUS_TRANSITION);
        }

        // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
        committee.applyStatusTransition(newStatus, newArchivedAt);
        return committeeRepository.save(committee);
    }

    // ========================================
    // メンバー管理
    // ========================================

    /**
     * メンバーのロールを変更する。
     * 認可: CHAIR のみ。
     */
    @Transactional
    public CommitteeMemberEntity updateMemberRole(Long committeeId, Long targetUserId,
                                                   CommitteeRole newRole, Long currentUserId) {
        LockedCommittee locked = lockCommitteeAndActiveMembers(committeeId);

        // ロック後の最新行で認可を再判定する。
        requireLockedRole(locked.activeMembers(), currentUserId, CommitteeRole.CHAIR);

        CommitteeMemberEntity member = getLockedMemberOrThrow(locked.activeMembers(), targetUserId);

        // CHAIR → 非CHAIR への変更時: CHAIR が 1 名以下になる場合はエラー
        if (CommitteeRole.CHAIR.equals(member.getRole()) && !CommitteeRole.CHAIR.equals(newRole)) {
            long chairCount = countLockedMembersWithRole(locked.activeMembers(), CommitteeRole.CHAIR);
            if (chairCount <= 1) {
                throw new BusinessException(CommitteeErrorCode.CHAIR_REQUIRED);
            }
        }

        member.updateRole(newRole);
        return committeeMemberRepository.save(member);
    }

    /**
     * メンバーを解任する。
     * 認可: CHAIR のみ。
     */
    @Transactional
    public void removeMember(Long committeeId, Long targetUserId, Long currentUserId) {
        LockedCommittee locked = lockCommitteeAndActiveMembers(committeeId);

        // ロック後の最新行で認可を再判定する。
        requireLockedRole(locked.activeMembers(), currentUserId, CommitteeRole.CHAIR);

        CommitteeMemberEntity member = getLockedMemberOrThrow(locked.activeMembers(), targetUserId);

        // CHAIR を解任する場合: CHAIR が 1 名以下になる場合はエラー
        if (CommitteeRole.CHAIR.equals(member.getRole())) {
            long chairCount = countLockedMembersWithRole(locked.activeMembers(), CommitteeRole.CHAIR);
            if (chairCount <= 1) {
                throw new BusinessException(CommitteeErrorCode.CHAIR_REQUIRED);
            }
        }

        member.leave();
        committeeMemberRepository.save(member);
    }

    /**
     * 委員会から自発的に離脱する。
     */
    @Transactional
    public void leaveCommittee(Long committeeId, Long currentUserId) {
        LockedCommittee locked = lockCommitteeAndActiveMembers(committeeId);

        // ロック後の最新行で、当該委員会の現役メンバー本人であることを再判定する。
        CommitteeMemberEntity member = requireLockedMember(locked.activeMembers(), currentUserId);

        // 唯一のCHAIRの場合は離脱不可
        if (CommitteeRole.CHAIR.equals(member.getRole())) {
            long chairCount = countLockedMembersWithRole(locked.activeMembers(), CommitteeRole.CHAIR);
            if (chairCount <= 1) {
                throw new BusinessException(CommitteeErrorCode.LAST_CHAIR_CANNOT_LEAVE);
            }
        }

        member.leave();
        committeeMemberRepository.save(member);
    }

    /**
     * メンバー一覧を取得する。
     * 認可: 委員会メンバーのみ。
     */
    public List<CommitteeMemberEntity> listMembers(Long committeeId, Long currentUserId) {
        getCommitteeOrThrow(committeeId);

        committeeAccessGuard.requireCommitteeMember(committeeId, currentUserId);

        return committeeMemberRepository.findByCommitteeIdAndLeftAtIsNull(committeeId);
    }

    // ========================================
    // プライベートヘルパーメソッド
    // ========================================

    /**
     * 委員会が存在するか確認し、存在しなければ NOT_FOUND をスローする。
     */
    private CommitteeEntity getCommitteeOrThrow(Long committeeId) {
        return committeeRepository.findById(committeeId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_FOUND));
    }

    /** 委員会親行を先に、その後に現役メンバー行を一定順序でロックする。 */
    private LockedCommittee lockCommitteeAndActiveMembers(Long committeeId) {
        CommitteeEntity committee = committeeRepository.findByIdForUpdate(committeeId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_FOUND));
        List<CommitteeMemberEntity> activeMembers = committeeMemberRepository
                .findByCommitteeIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(committeeId);
        return new LockedCommittee(committee, activeMembers);
    }

    private CommitteeMemberEntity requireLockedMember(
            List<CommitteeMemberEntity> activeMembers, Long userId) {
        return activeMembers.stream()
                .filter(member -> userId.equals(member.getUserId()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_002));
    }

    private CommitteeMemberEntity getLockedMemberOrThrow(
            List<CommitteeMemberEntity> activeMembers, Long userId) {
        return activeMembers.stream()
                .filter(member -> userId.equals(member.getUserId()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_MEMBER));
    }

    private void requireLockedRole(
            List<CommitteeMemberEntity> activeMembers, Long userId, CommitteeRole role) {
        CommitteeMemberEntity member = requireLockedMember(activeMembers, userId);
        if (member.getRole() != role) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private long countLockedMembersWithRole(
            List<CommitteeMemberEntity> activeMembers, CommitteeRole role) {
        return activeMembers.stream()
                .filter(member -> member.getRole() == role)
                .count();
    }

    private record LockedCommittee(
            CommitteeEntity committee,
            List<CommitteeMemberEntity> activeMembers) {
    }

    /**
     * 委員会の現役メンバー数を取得する。
     */
    public int getMemberCount(Long committeeId) {
        return committeeMemberRepository.findByCommitteeIdAndLeftAtIsNull(committeeId).size();
    }

    /**
     * ユーザーの委員会ロールを取得する。非メンバーの場合は null を返す。
     */
    public CommitteeRole getCommitteeRole(Long committeeId, Long userId) {
        return committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, userId)
                .map(CommitteeMemberEntity::getRole)
                .orElse(null);
    }
}
