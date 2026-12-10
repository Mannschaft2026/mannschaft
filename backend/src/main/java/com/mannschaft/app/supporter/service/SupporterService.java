package com.mannschaft.app.supporter.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.provisioning.service.ProvisioningGate;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.SupporterErrorCode;
import com.mannschaft.app.supporter.dto.BulkApproveRequest;
import com.mannschaft.app.supporter.dto.FollowStatusResponse;
import com.mannschaft.app.supporter.dto.SupporterApplicationResponse;
import com.mannschaft.app.supporter.dto.SupporterResponse;
import com.mannschaft.app.supporter.dto.SupporterSettingsResponse;
import com.mannschaft.app.supporter.dto.UpdateSupporterSettingsRequest;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import com.mannschaft.app.supporter.entity.SupporterSettingsEntity;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import com.mannschaft.app.supporter.repository.SupporterSettingsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;

/**
 * サポーター申請・管理サービス。
 * チーム・組織共通のサポーター申請フロー（申請/承認/却下/設定管理）を担当する。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class SupporterService {

    private static final DateTimeFormatter ISO_FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final SupporterApplicationRepository applicationRepository;
    private final SupporterSettingsRepository settingsRepository;
    private final MembershipService membershipService;
    private final MembershipRepository membershipRepository;
    private final UserRepository userRepository;
    private final MediaUrlResolver mediaUrlResolver;
    private final ProvisioningGate provisioningGate;
    private final MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;
    // ========================================
    // フォロー申請
    // ========================================

    /**
     * サポーター申請を行う。
     * autoApprove=true なら即時承認（SUPPORTER ロール付与）、false なら PENDING 申請を作成する。
     *
     * @param userId    申請ユーザーID
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @return 申請後のフォロー状態
     */
    @Transactional
    public ApiResponse<FollowStatusResponse> follow(Long userId, String scopeType, Long scopeId) {
        // 運営アカウント（SYSTEM_ADMIN）はサポーター（フォロー）にもなれない（戦役 Z-A PR2）。申請行も作らない。
        // 判定は Team/OrganizationController が取引の外で済ませる（supporter の取引を role へ越境させない。D-3T）。
        PlatformAccountAffiliationPolicy.assertJudgedAffiliatable(userId);
        // 柱②-3 販促プロビジョニングゲート（AC11）: PROVISIONED（承諾前の事前作成状態）スコープへの
        // サポーター申請を遮断する。
        provisioningGate.requireActive(scopeId, scopeType);

        ScopeType scope = ScopeType.valueOf(scopeType);

        // 既にアクティブなメンバーシップがあれば申請不可
        boolean alreadyMember = membershipRepository.existsActiveByUserAndScope(userId, scope, scopeId);
        if (alreadyMember) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_002);
        }
        // 入口の関所（CMP-261124-0159・F01.2 03）: 非公開チームには SUPPORTER 在籍も PENDING 申請も作らない（403 TEAM_073）。
        // 通常は入口の可視性ゲート（VISIBILITY_001）で止まる。ゲートを越えて呼ばれた場合の最後の防御。
        // ロック順（users → teams）は関所が守る（申請者の users 行 → チーム行）。
        requireSupporterEntryAllowed(scopeType, scopeId, userId);

        boolean autoApprove = getSettings(scopeType, scopeId).autoApprove();

        if (autoApprove) {
            // 即時承認: SUPPORTER メンバーシップを付与
            MembershipCreateRequest req = new MembershipCreateRequest();
            req.setUserId(userId);
            req.setScopeType(scope);
            req.setScopeId(scopeId);
            req.setRoleKind(RoleKind.SUPPORTER);
            req.setSource("SELF_SUPPORTER_REGISTRATION");
            membershipService.join(req);
            log.info("サポーター即時承認: scopeType={}, scopeId={}, userId={}", scopeType, scopeId, userId);
            return ApiResponse.of(FollowStatusResponse.approved());
        }
        else {
            // 手動承認: PENDING 申請を作成
            boolean alreadyApplied = applicationRepository.existsByScopeTypeAndScopeIdAndUserIdAndStatus(
                    scopeType, scopeId, userId, SupporterApplicationStatus.PENDING);
            if (alreadyApplied) {
                throw new BusinessException(SupporterErrorCode.SUPPORTER_001);
            }

            applicationRepository.save(SupporterApplicationEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .userId(userId)
                    .status(SupporterApplicationStatus.PENDING)
                    .build());
            log.info("サポーター申請作成: scopeType={}, scopeId={}, userId={}", scopeType, scopeId, userId);
            return ApiResponse.of(FollowStatusResponse.pending());
        }
    }

    /**
     * サポーター登録・申請を取り消す。
     * APPROVED（SUPPORTER ロール保持）または PENDING（申請中）どちらの状態でも取消可能。
     *
     * @param userId    ユーザーID
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     */
    @Transactional
    public void unfollow(Long userId, String scopeType, Long scopeId) {
        ScopeType scope = ScopeType.valueOf(scopeType);

        // CMP-261001-0835 AC-14 / 検分修繕: 解除対象は SUPPORTER のアクティブ所属と PENDING 申請のみ
        // （MEMBER/ADMIN の所属・user_roles には一切触れない。設計書「組織フォロー解除フロー」手順2）。
        // MEMBER/ADMIN 等の正規所属が既にある場合は、PENDING 申請が併存していても
        // 所属・user_roles・申請を一切変更せず 404(SUPPORTER_007) とする
        // （正規メンバーに対してサポーター解除操作は意味を持たないため）。
        Optional<MembershipEntity> activeMembership = membershipRepository.findActiveByUserAndScope(
                userId, scope, scopeId);
        if (activeMembership.isPresent() && activeMembership.get().getRoleKind() != RoleKind.SUPPORTER) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_007);
        }
        Optional<MembershipEntity> activeSupporterMembership = activeMembership
                .filter(m -> m.getRoleKind() == RoleKind.SUPPORTER);
        Optional<SupporterApplicationEntity> pendingApplication =
                applicationRepository.findByScopeTypeAndScopeIdAndUserIdAndStatus(
                        scopeType, scopeId, userId, SupporterApplicationStatus.PENDING);

        if (activeSupporterMembership.isEmpty() && pendingApplication.isEmpty()) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_007);
        }

        // APPROVED: SUPPORTER メンバーシップを退会
        activeSupporterMembership.ifPresent(m -> {
            MembershipLeaveRequest leaveReq = new MembershipLeaveRequest();
            leaveReq.setLeaveReason(LeaveReason.SELF);
            membershipService.leave(m.getId(), leaveReq);
        });

        // PENDING: 申請レコードを削除
        pendingApplication.ifPresent(applicationRepository::delete);

        log.info("サポーター解除: scopeType={}, scopeId={}, userId={}", scopeType, scopeId, userId);
    }

    /**
     * ユーザーのフォロー状態を取得する。
     *
     * @param userId    ユーザーID
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @return NONE / PENDING / APPROVED
     */
    public ApiResponse<FollowStatusResponse> getFollowStatus(Long userId, String scopeType, Long scopeId) {
        ScopeType scope = ScopeType.valueOf(scopeType);

        // SUPPORTER メンバーシップ保持 → APPROVED
        boolean isApproved = membershipRepository.existsActiveByUserAndScopeAndRoleKind(
                userId, scope, scopeId, RoleKind.SUPPORTER);
        if (isApproved) {
            return ApiResponse.of(FollowStatusResponse.approved());
        }

        // PENDING 申請あり → PENDING
        boolean isPending = applicationRepository.existsByScopeTypeAndScopeIdAndUserIdAndStatus(
                scopeType, scopeId, userId, SupporterApplicationStatus.PENDING);
        if (isPending) {
            return ApiResponse.of(FollowStatusResponse.pending());
        }

        return ApiResponse.of(FollowStatusResponse.none());
    }

    // ========================================
    // 管理者向け: サポーター一覧
    // ========================================

    /**
     * 承認済みサポーター一覧を取得する（ページネーション）。
     *
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @param pageable  ページングパラメータ
     */
    public PagedResponse<SupporterResponse> getSupporters(String scopeType, Long scopeId, Pageable pageable) {
        ScopeType scope = ScopeType.valueOf(scopeType);

        Page<MembershipEntity> page = membershipRepository.findByScopeAndActiveAndRoleKind(
                scope, scopeId, RoleKind.SUPPORTER, pageable);

        List<SupporterResponse> data = page.getContent().stream()
                .map(m -> {
                    UserEntity user = userRepository.findById(m.getUserId()).orElse(null);
                    String fullName = user != null ? user.getLastName() + " " + user.getFirstName() : "不明";
                    String avatarUrl = user != null ? mediaUrlResolver.resolve(user.getAvatarUrl()) : null;
                    String followedAt = m.getJoinedAt() != null
                            ? m.getJoinedAt().format(ISO_FORMATTER)
                            : null;
                    return new SupporterResponse(m.getUserId(), fullName, avatarUrl, followedAt);
                })
                .toList();

        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                page.getTotalElements(), page.getNumber(), page.getSize(), page.getTotalPages());
        return PagedResponse.of(data, meta);
    }

    // ========================================
    // 管理者向け: 申請一覧
    // ========================================

    /**
     * サポーター申請一覧を取得する（全ステータス、ページネーション）。
     * フロントエンドは PENDING のみ表示するが、バックエンドは全ステータスを返す。
     *
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @param pageable  ページングパラメータ
     */
    public PagedResponse<SupporterApplicationResponse> getApplications(
            String scopeType, Long scopeId, Pageable pageable) {

        Page<SupporterApplicationEntity> page = applicationRepository
                .findByScopeTypeAndScopeIdOrderByCreatedAtDesc(scopeType, scopeId, pageable);

        List<SupporterApplicationResponse> data = page.getContent().stream()
                .map(app -> {
                    UserEntity user = userRepository.findById(app.getUserId()).orElse(null);
                    String fullName = user != null ? user.getLastName() + " " + user.getFirstName() : "不明";
                    String avatarUrl = user != null ? mediaUrlResolver.resolve(user.getAvatarUrl()) : null;
                    return new SupporterApplicationResponse(
                            app.getId(),
                            app.getUserId(),
                            fullName,
                            avatarUrl,
                            app.getMessage(),
                            app.getStatus().name(),
                            app.getCreatedAt().format(ISO_FORMATTER));
                })
                .toList();

        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                page.getTotalElements(), page.getNumber(), page.getSize(), page.getTotalPages());
        return PagedResponse.of(data, meta);
    }

    // ========================================
    // 管理者向け: 個別・一括承認/却下
    // ========================================

    /**
     * 承認の対象になる申請者のユーザー ID（存在しない申請は含めない）。申請者は申請の作成後に変わらない。
     * Controller が承認の取引の外で運営アカウントの判定に使う（戦役 Z-A PR2。supporter の取引を role へ越境させない。
     * D-3T）。帰属・状態の確認は承認の取引が従来どおり行う。
     *
     * @param applicationIds 申請 ID
     * @return 申請者のユーザー ID
     */
    public List<Long> findApplicantUserIds(java.util.Collection<Long> applicationIds) {
        return applicationRepository.findAllById(applicationIds).stream()
                .map(SupporterApplicationEntity::getUserId)
                .distinct()
                .toList();
    }

    /**
     * サポーター申請を個別承認する。
     * 申請ステータスを APPROVED に変更し、SUPPORTER ロールを付与する。
     *
     * @param applicationId 申請ID
     * @param scopeType     TEAM または ORGANIZATION（申請の帰属確認用）
     * @param scopeId       チームID または 組織ID
     */
    @Transactional
    public void approve(Long applicationId, String scopeType, Long scopeId) {
        // 申請行は非ロックで読んで申請者を知るだけ。対象スコープの申請に限る（スコープ外の申請者の users 行はロックしない）（存在・帰属・状態の検証は関所の後。不在でも関所の拒否を先に返す優先順位を保つ）。
        Long[] applicantIds = applicationRepository.findByIdAndScopeTypeAndScopeId(applicationId, scopeType, scopeId)
                .map(a -> new Long[] {a.getUserId()}).orElseGet(() -> new Long[0]);
        // 入口の関所（CMP-261124-0159）: 申請者の users 行を先にロックしてから、チーム行を FOR SHARE で読み、
        // 非公開なら 403 TEAM_073（ロック順 users → teams → 申請・在籍）。
        requireSupporterEntryAllowed(scopeType, scopeId, applicantIds);
        SupporterApplicationEntity app = findPendingApplicationOrThrow(applicationId, scopeType, scopeId);
        app.updateStatus(SupporterApplicationStatus.APPROVED);

        MembershipCreateRequest req = new MembershipCreateRequest();
        req.setUserId(app.getUserId());
        req.setScopeType(ScopeType.valueOf(scopeType));
        req.setScopeId(scopeId);
        req.setRoleKind(RoleKind.SUPPORTER);
        req.setSource("SUPPORTER_APPLICATION");
        membershipService.join(req);
        log.info("サポーター承認: applicationId={}, userId={}", applicationId, app.getUserId());
    }

    /**
     * サポーター申請を個別却下する。
     *
     * @param applicationId 申請ID
     * @param scopeType     TEAM または ORGANIZATION（申請の帰属確認用）
     * @param scopeId       チームID または 組織ID
     */
    @Transactional
    public void reject(Long applicationId, String scopeType, Long scopeId) {
        SupporterApplicationEntity app = findPendingApplicationOrThrow(applicationId, scopeType, scopeId);
        app.updateStatus(SupporterApplicationStatus.REJECTED);
        log.info("サポーター却下: applicationId={}, userId={}", applicationId, app.getUserId());
    }

    /**
     * サポーター申請を一括承認する。
     *
     * @param request   applicationIds を含むリクエスト
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     */
    @Transactional
    public void bulkApprove(BulkApproveRequest request, String scopeType, Long scopeId) {
        Long[] applicantIds = applicationRepository.findAllByIdInAndScopeTypeAndScopeId(request.getApplicationIds(), scopeType, scopeId).stream()
                .map(SupporterApplicationEntity::getUserId).toArray(Long[]::new);
        // 入口の関所（CMP-261124-0159）: 対象ユーザーを ID 昇順で全員ロックしてからチーム行を取る（users → teams）。
        // 非公開チームでは全体を拒否する（1 件も承認しない）。
        requireSupporterEntryAllowed(scopeType, scopeId, applicantIds);
        ScopeType scope = ScopeType.valueOf(scopeType);
        for (Long appId : request.getApplicationIds()) {
            SupporterApplicationEntity app = findPendingApplicationOrThrow(appId, scopeType, scopeId);
            app.updateStatus(SupporterApplicationStatus.APPROVED);

            MembershipCreateRequest req = new MembershipCreateRequest();
            req.setUserId(app.getUserId());
            req.setScopeType(scope);
            req.setScopeId(scopeId);
            req.setRoleKind(RoleKind.SUPPORTER);
            req.setSource("SUPPORTER_APPLICATION");
            membershipService.join(req);
        }
        log.info("サポーター一括承認: scopeType={}, scopeId={}, count={}",
                scopeType, scopeId, request.getApplicationIds().size());
    }

    // ========================================
    // 管理者向け: 設定
    // ========================================

    /**
     * サポーター設定を取得する。設定レコードが存在しない場合は autoApprove=true を返す。
     *
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     */
    public SupporterSettingsResponse getSettings(String scopeType, Long scopeId) {
        return settingsRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .map(s -> new SupporterSettingsResponse(s.isAutoApprove()))
                .orElse(new SupporterSettingsResponse(true)); // デフォルト: 自動承認ON
    }

    /**
     * サポーター設定を更新する。設定レコードが存在しない場合は新規作成する。
     *
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @param request   更新内容
     */
    @Transactional
    public SupporterSettingsResponse updateSettings(
            String scopeType, Long scopeId, UpdateSupporterSettingsRequest request) {

        SupporterSettingsEntity settings = settingsRepository
                .findByScopeTypeAndScopeId(scopeType, scopeId)
                .orElse(SupporterSettingsEntity.builder()
                        .scopeType(scopeType)
                        .scopeId(scopeId)
                        .autoApprove(request.isAutoApprove())
                        .build());

        settings.updateAutoApprove(request.isAutoApprove());
        settingsRepository.save(settings);
        log.info("サポーター設定更新: scopeType={}, scopeId={}, autoApprove={}",
                scopeType, scopeId, request.isAutoApprove());
        return new SupporterSettingsResponse(settings.isAutoApprove());
    }

    // ========================================
    // 内部ヘルパー
    // ========================================

    /**
     * TEAM なら、チーム行を FOR SHARE で読み、非公開チームなら 403 TEAM_073（F01.2 03「サポーター入口の拒否」）。
     * ロック順の規則（users → teams → supporter_applications・memberships）を守るため、各入口の最初の書き込みより前に呼ぶ。
     * 申請者の users 行のロックは関所が先に行う（MembershipGrantService#grantRole と同じ順）。
     */
    private void requireSupporterEntryAllowed(String scopeType, Long scopeId, Long... applicantIds) {
        if ("TEAM".equals(scopeType)) {
            membersOnlyTeamEntryGuard.lockUsersThenAssertSupporterEntryAllowed(scopeId, applicantIds);
        }
    }

    private SupporterApplicationEntity findPendingApplicationOrThrow(
            Long applicationId, String scopeType, Long scopeId) {
        SupporterApplicationEntity app = applicationRepository.findById(applicationId)
                .orElseThrow(() -> new BusinessException(SupporterErrorCode.SUPPORTER_003));

        // スコープの不一致チェック（他チームの申請を誤操作しないよう保護）
        if (!app.getScopeType().equals(scopeType) || !app.getScopeId().equals(scopeId)) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_003);
        }

        if (app.getStatus() != SupporterApplicationStatus.PENDING) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_004);
        }

        return app;
    }
}
