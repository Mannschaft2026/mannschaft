package com.mannschaft.app.supporter.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.paging.PageRequests;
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
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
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
    // READ COMMITTED: users 行のロック待ちより前の snapshot を在籍の再確認へ持ち越さず、在籍・申請の INSERT を妨げる
    // ギャップロックも取らない（下の「在籍の再確認」。ShiftSwapService#createSwapRequest・VillageMembershipSlotService と同じ作法）。
    @Transactional(isolation = Isolation.READ_COMMITTED)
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
        // 自己登録の関所（CMP-261010-1127 C1''。0159 の入口の関所を自己登録向けに置き換える）: 申請者の users 行を FOR UPDATE で
        // 取ってから、スコープ行を deleted_at IS NULL 条件の FOR SHARE で読み、ロックして読んだ値だけで判定する
        // （不在 404・アーカイブ 403 VISIBILITY_001・チームのメンバー限定 403 TEAM_073・PUBLIC 以外 403 VISIBILITY_001・
        // 受け入れ OFF 403 MEMBERSHIP_SUPPORTER_DISABLED）。設定の変更・削除・アーカイブ（スコープ行の FOR UPDATE）と直列化され、
        // Controller の事前検査と変更との競合の窓を閉じる。ロック順は users → スコープ行 → 申請・在籍の書き込み。
        // 在籍中の 409 SUPPORTER_002 は従来どおりこの関所より前で返す（既存の契約）。承認・一括承認には当てない。
        membersOnlyTeamEntryGuard.lockUsersThenAssertSelfRegistrationAllowed(scopeType, scopeId, userId);
        // 在籍の再確認（CMP-261010-1127 検分 高）: 冒頭の在籍判定は users 行のロックより前の読みで、招待承諾
        // （users 行 → 在籍を作る）がその間にコミットすると見落とす。users 行のロックを取った後に在籍を読み直し、在籍済みなら
        // 409 SUPPORTER_002 にする（在籍と PENDING を併存させない）。在籍を作る経路（招待承諾・参加申請承認・承認・自己登録）は
        // どれも先に同じ users 行を FOR UPDATE で取るので、ロック取得後には相手の在籍はコミット済み。この取引は READ COMMITTED
        // （メソッドの注釈）なので、非ロック読みでもロック取得後の確定値を読む。在籍行をロック読みしない理由: 行が無いと
        // REPEATABLE READ のロック読みはギャップロックを取り、別利用者どうしの自己登録（自動承認）が同じ隙間へ INSERT して
        // 互いに待ちデッドロックする（VillageMembershipSlotService と同じ理由・同じ回避）。
        if (membershipService.isActiveMember(userId, scope, scopeId)) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_002);
        }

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
            // 重複の判定は一意制約 uq_supporter_app (scope_type, scope_id, user_id) と同じ単位で、ステータスを問わず既存の
            // 申請行を見る（CMP-261010-1127 第4回検分）。PENDING なら従来どおり 409 SUPPORTER_001。PENDING 以外
            // （REJECTED・APPROVED）の行が残っている場合も、INSERT が一意制約違反で 500 にならないよう 409 SUPPORTER_001 にする
            // （却下・承認後の再申請をどう扱うかは未決。ここで再申請を許可しない）。users 行のロック後の READ COMMITTED の読みなので、
            // 却下（users → 申請）が先にコミットした REJECTED も見える。
            boolean alreadyApplied = applicationRepository.existsByScopeTypeAndScopeIdAndUserId(scopeType, scopeId, userId);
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
     * サポーター申請のページを取得する（申請者の氏名・アイコンは含まない。応答の組み立ては
     * {@link SupporterApplicationListFacade} が行う）。
     *
     * <p>{@code status} を省けば全状態、指定すればその状態だけを返す（CMP-261010-1127 AC-22。管理パネルは PENDING を指定する）。
     * 並びは {@code created_at DESC, id DESC} に固定し（要求のソート指定は使わない）、同じ作成日時がページの境目をまたいでも
     * 重複・欠落しない。</p>
     *
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @param status    絞り込む状態（null なら全状態）
     * @param pageable  ページングパラメータ（ページ番号と件数だけを使う）
     */
    public Page<ApplicationPageItem> findApplicationPage(
            String scopeType, Long scopeId, SupporterApplicationStatus status, Pageable pageable) {
        // ページ番号・件数は検証・上限丸めのうえ使い、要求のソート指定は捨てる（並びは問い合わせで固定）
        Pageable unsorted = PageRequests.of(pageable.getPageNumber(), pageable.getPageSize());
        // 内容と件数を常に 1 本ずつ引く（Spring Data の Page 取得はページが埋まらないと COUNT を省くため、本数が件数で変わる）
        List<SupporterApplicationEntity> content = status == null
                ? applicationRepository.findPageByScope(scopeType, scopeId, unsorted)
                : applicationRepository.findPageByScopeAndStatus(scopeType, scopeId, status, unsorted);
        long total = status == null
                ? applicationRepository.countByScopeTypeAndScopeId(scopeType, scopeId)
                : applicationRepository.countByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, status);
        return new PageImpl<>(content, unsorted, total).map(app -> new ApplicationPageItem(app.getId(), app.getUserId(), app.getMessage(),
                app.getStatus().name(), app.getCreatedAt().format(ISO_FORMATTER)));
    }

    /**
     * {@link #findApplicationPage} の 1 件（Entity を Service の外へ出さない最小値。D-1 API 境界）。
     *
     * @param id        申請 ID
     * @param userId    申請者のユーザー ID
     * @param message   申請メッセージ（null 可）
     * @param status    PENDING / APPROVED / REJECTED
     * @param createdAt 申請日時（ISO8601）
     */
    public record ApplicationPageItem(Long id, Long userId, String message, String status, String createdAt) {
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
        // 申請者の users 行を申請行の更新より先に FOR UPDATE で取る（CMP-261010-1127 第3回検分）。ロック順を自己登録
        // （users → スコープ行 → 申請・在籍）・承認（users → teams → 申請・在籍）と同じ users → 申請 にそろえ、自己登録と
        // 直列化する（自己登録が users を握った後に却下が PENDING → REJECTED をコミットすると、READ COMMITTED の自己登録の
        // 重複検査が PENDING を見失い、申請の一意制約違反で 500 になる）。申請行は非ロックで読んで申請者を知るだけ。
        // 対象スコープの申請に限る（スコープ外の申請者の users 行はロックしない。存在・帰属・状態の検証は従来どおり後で行う）。
        Long[] applicantIds = applicationRepository.findByIdAndScopeTypeAndScopeId(applicationId, scopeType, scopeId)
                .map(a -> new Long[] {a.getUserId()}).orElseGet(() -> new Long[0]);
        membersOnlyTeamEntryGuard.lockUsersInIdOrder(applicantIds);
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
