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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard.SelfRegistrationDecision;
import com.mannschaft.app.common.visibility.VisibilityErrorCode;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.supporter.repository.SupporterApplicantView;
import com.mannschaft.app.team.TeamErrorCode;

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
        // 自己登録の関所（CMP-261010-1127 C1''・CMP-261010-1128 §2.2）: 申請者の users 行を FOR UPDATE で取ってから、スコープ行を
        // deleted_at IS NULL 条件の FOR SHARE で読み、ロックして読んだ値とブロックの有無から判定結果を返す（例外は投げない）。
        // 設定の変更・削除・アーカイブ（スコープ行の FOR UPDATE）・ブロック（users 行の FOR UPDATE）と直列化され、Controller の
        // 事前検査と変更との競合の窓を閉じる。ロック順は users → スコープ行 → 申請・在籍の書き込み。外部応答への変換は
        // この一箇所（§2.1-4 の表）。在籍中の 409 SUPPORTER_002 は従来どおりこの関所より前で返す（既存の契約）。
        boolean restricted = toRestrictedOrThrow(scopeType,
                membersOnlyTeamEntryGuard.lockUsersThenAssertSelfRegistrationAllowed(scopeType, scopeId, userId));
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

        // 限定公開（申請可の段）への申請は、自動承認の設定を読まずに常に手動承認（PENDING。CMP-261010-1128 御裁可 A1）。
        // 完了条件「管理者の承認で閲覧可能」と整合し、既定 ON（設定行なし）による即時承認の事故を防ぐ。PUBLIC は従来どおり。
        boolean autoApprove = !restricted && getSettings(scopeType, scopeId).autoApprove();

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
    // READ COMMITTED（CMP-261010-1128 §2.1-6）: 本人の users 行 → スコープ行の共有ロックを取ってから、在籍・PENDING を読む。
    // 承認（users → スコープ行 → 申請・在籍）と直列化して、承認と交差して APPROVED 行を消したり在籍だけ残したりしない。users を
    // 取らないメンバー限定化（チーム行 FOR UPDATE）とはチーム行で直列化し、変更のコミット後の在籍・申請を読む。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void unfollow(Long userId, String scopeType, Long scopeId) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        // 拒否はしない（メンバー限定・受け入れ OFF・アーカイブでも本人の取消・解除はできる。1127 C1''）。正規所属の 404 SUPPORTER_007 は
        // ロックの後の読みで従来どおり最初に判定する。
        membersOnlyTeamEntryGuard.lockUserThenShareScopeRow(scopeType, scopeId, userId);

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
     * 承認の対象になる申請の {@code (applicationId, userId)} を、要求のスコープで絞って読む（CMP-261010-1128 §2.3。不在・他スコープの
     * 申請は含めない）。申請者は申請の作成後に変わらない。Controller が承認の取引の外で 1 回だけ取り、その申請者で運営アカウントを
     * 判定し（戦役 Z-A PR2。supporter の取引を role へ越境させない。D-3T）、同じ投影を {@link #approve}・{@link #bulkApprove} に渡す。
     *
     * @param applicationIds 申請 ID
     * @param scopeType      TEAM または ORGANIZATION
     * @param scopeId        チーム ID または組織 ID
     * @return 投影
     */
    public ApplicantProjection findApplicantProjection(Collection<Long> applicationIds, String scopeType, Long scopeId) {
        List<Long> ids = applicationIds == null ? List.of()
                : applicationIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return ApplicantProjection.of(Map.of());
        }
        Map<Long, Long> userIdByApplicationId = new LinkedHashMap<>();
        for (SupporterApplicantView view : applicationRepository.findApplicantsByIdInAndScope(ids, scopeType, scopeId)) {
            userIdByApplicationId.put(view.getId(), view.getUserId());
        }
        return ApplicantProjection.of(userIdByApplicationId);
    }

    /**
     * サポーター申請を個別承認する（手順は {@link #prepareApproval}・{@link ApprovalPlan#markApproved}。CMP-261010-1128 §2.3）。
     *
     * @param applicationId 申請ID
     * @param scopeType     TEAM または ORGANIZATION（申請の帰属確認用）
     * @param scopeId       チームID または 組織ID
     * @param projection    Controller が取引の外で取った投影（運営アカウントの判定に使ったものと同じ）
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void approve(Long applicationId, String scopeType, Long scopeId, ApplicantProjection projection) {
        ApprovalPlan plan = prepareApproval(List.of(applicationId), scopeType, scopeId, projection);
        // 5. 在籍（1 本）→ 6. 書き込み（在籍は membership の公開窓口だけで読み書きする）
        for (Long userId : plan.markApproved(
                membershipService.findActiveRoleKinds(plan.scope(), scopeId, plan.applicantIds()))) {
            membershipService.join(supporterJoinRequest(userId, plan.scope(), scopeId));
        }
        log.info("サポーター承認: scopeType={}, scopeId={}, applicationId={}", scopeType, scopeId, applicationId);
    }

    /**
     * サポーター申請を個別却下する。
     *
     * <p>CMP-261010-1128 §2.3: 取引の中の最初の読みとして申請者を投影で取り、申請者の users 行を FOR UPDATE で取ってから
     * 申請行をロック読みで確定する（ロック順 users → 申請。自己登録・承認と同じ）。メンバー限定の拒否はかけない（メンバー限定の
     * チームに残った PENDING も却下できる）。</p>
     *
     * @param applicationId 申請ID
     * @param scopeType     TEAM または ORGANIZATION（申請の帰属確認用）
     * @param scopeId       チームID または 組織ID
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void reject(Long applicationId, String scopeType, Long scopeId) {
        // 申請者の users 行を申請行の更新より先に FOR UPDATE で取る（CMP-261010-1127 第3回検分）。自己登録が users を握った後に
        // 却下が PENDING → REJECTED をコミットすると、READ COMMITTED の自己登録の重複検査が PENDING を見失い、申請の一意制約違反で
        // 500 になるため直列化する。対象スコープの申請に限る（スコープ外の申請者の users 行はロックしない）。
        ApplicantProjection projection = findApplicantProjection(List.of(applicationId), scopeType, scopeId);
        membersOnlyTeamEntryGuard.lockUsersInIdOrder(projection.userIds().toArray(Long[]::new));
        SupporterApplicationEntity app = lockPendingApplicationsInRequestOrder(
                List.of(applicationId), scopeType, scopeId, projection).get(0);
        app.updateStatus(SupporterApplicationStatus.REJECTED);
        log.info("サポーター却下: applicationId={}, userId={}", applicationId, app.getUserId());
    }

    /**
     * サポーター申請を一括承認する（手順は {@link #prepareApproval}・{@link ApprovalPlan#markApproved}。1 件でも拒否なら全体を巻き戻す）。
     *
     * @param request    applicationIds を含むリクエスト（重複を含む並びのまま処理する）
     * @param scopeType  TEAM または ORGANIZATION
     * @param scopeId    チームID または 組織ID
     * @param projection Controller が取引の外で取った投影（運営アカウントの判定に使ったものと同じ）
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void bulkApprove(BulkApproveRequest request, String scopeType, Long scopeId, ApplicantProjection projection) {
        ApprovalPlan plan = prepareApproval(request.getApplicationIds(), scopeType, scopeId, projection);
        // 5. 在籍（一括でも 1 本）→ 6. 書き込み
        for (Long userId : plan.markApproved(
                membershipService.findActiveRoleKinds(plan.scope(), scopeId, plan.applicantIds()))) {
            membershipService.join(supporterJoinRequest(userId, plan.scope(), scopeId));
        }
        log.info("サポーター一括承認: scopeType={}, scopeId={}, count={}",
                scopeType, scopeId, request.getApplicationIds().size());
    }

    /**
     * 承認・一括承認の手順 1〜4（CMP-261010-1128 §2.3。最初の書き込みより前に判定を終える）。手順 5（在籍）・6（書き込み）は
     * {@link ApprovalPlan#markApproved} と公開の承認メソッドの入会。
     *
     * <ol>
     *   <li>要求 ID が投影にあるか。無ければ 404 {@code SUPPORTER_003}（ロック・書き込みなし。メンバー限定の 403 {@code TEAM_073} より先）。</li>
     *   <li>申請者の users 行を ID 順に FOR UPDATE（両スコープ）。チームは続けてチーム行を FOR SHARE で読み、メンバー限定なら
     *       403 {@code TEAM_073}（0159 の承認の拒否。{@link MembersOnlyTeamEntryGuard#lockUsersThenAssertSupporterEntryAllowed}）。</li>
     *   <li>申請行を IN の 1 本でロック読みし、要求の並び順に存在・PENDING を確定（同じ ID の 2 回目は処理済みとして 409 {@code SUPPORTER_004}）。
     *       3b. 運営アカウントの拒否（取引の外で済ませた判定結果。在籍の分岐より前）。</li>
     *   <li>ブロック（1 本）→ 403 {@code TEAM_004}。</li>
     * </ol>
     *
     * <p>在籍の読み書き（membership）はこのメソッドに置かず、公開の承認メソッドから membership の公開窓口で行う
     * （共通手順を越境トランザクションの入口にしない。D-3T）。</p>
     */
    private ApprovalPlan prepareApproval(List<Long> requestedIds, String scopeType, Long scopeId,
                                         ApplicantProjection projection) {
        // 1. 投影と要求の照合（ロックより前）
        List<Long> applicantIds = applicantIdsInRequestOrder(requestedIds, projection);
        // 2. users → スコープ行（チームはメンバー限定の承認拒否 TEAM_073）
        Long[] lockTargets = applicantIds.toArray(Long[]::new);
        if ("TEAM".equals(scopeType)) {
            membersOnlyTeamEntryGuard.lockUsersThenAssertSupporterEntryAllowed(scopeId, lockTargets);
        } else {
            membersOnlyTeamEntryGuard.lockUsersInIdOrder(lockTargets);
        }
        // 3. 申請行のロック読み（要求の並び順に確定）
        List<SupporterApplicationEntity> apps =
                lockPendingApplicationsInRequestOrder(requestedIds, scopeType, scopeId, projection);
        // 3b. 運営アカウントの拒否（全員。在籍の分岐より前に置くので在籍の有無にかかわらず効く）
        applicantIds.forEach(PlatformAccountAffiliationPolicy::assertJudgedAffiliatable);
        // 4. ブロック（READ COMMITTED の非ロック読み。users のロック後なのでコミット済みのブロックを見る）
        if (!membersOnlyTeamEntryGuard.findBlockedUserIds(scopeType, scopeId, applicantIds).isEmpty()) {
            throw new BusinessException(TeamErrorCode.TEAM_004);
        }
        return new ApprovalPlan(ScopeType.valueOf(scopeType), applicantIds, apps);
    }

    /** 手順 6 の後半で在籍の無い申請者を SUPPORTER として入会させる要求（入会そのものは公開の承認メソッドが membership の窓口で行う）。 */
    private static MembershipCreateRequest supporterJoinRequest(Long userId, ScopeType scope, Long scopeId) {
        MembershipCreateRequest req = new MembershipCreateRequest();
        req.setUserId(userId);
        req.setScopeType(scope);
        req.setScopeId(scopeId);
        req.setRoleKind(RoleKind.SUPPORTER);
        req.setSource("SUPPORTER_APPLICATION");
        return req;
    }

    /**
     * 承認の手順 1〜4 を通った申請（要求の並び順・同じ申請の重複なし）と申請者（要求の並び順・重複なし）。
     *
     * @param scope        スコープ種別
     * @param applicantIds 申請者のユーザー ID
     * @param applications ロック読みで確定した PENDING の申請
     */
    private record ApprovalPlan(ScopeType scope, List<Long> applicantIds, List<SupporterApplicationEntity> applications) {

        /**
         * 手順 5（在籍の分岐）と手順 6 の前半（申請を APPROVED）。正規在籍（SUPPORTER 以外）があれば 409
         * {@code MEMBERSHIP_ACTIVE_EXISTS}（書き込みより前）。アクティブな SUPPORTER 在籍の申請者は在籍を作らず申請だけ APPROVED にする
         * （御裁可 D1。PENDING の後で SUPPORTER 招待を承諾した等）。
         *
         * @param activeRoleKinds 申請者のアクティブ在籍の所属ロール種別
         * @return 在籍を作る申請者（申請の並び順）
         */
        List<Long> markApproved(Map<Long, RoleKind> activeRoleKinds) {
            for (Long userId : applicantIds) {
                RoleKind active = activeRoleKinds.get(userId);
                if (active != null && active != RoleKind.SUPPORTER) {
                    throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_ACTIVE_EXISTS);
                }
            }
            Set<Long> toJoin = new LinkedHashSet<>();
            for (SupporterApplicationEntity app : applications) {
                app.updateStatus(SupporterApplicationStatus.APPROVED);
                if (activeRoleKinds.get(app.getUserId()) != RoleKind.SUPPORTER) {
                    // 同じ申請者は 1 度だけ入会させる（2 件目以降は 1 件目で作る在籍を SUPPORTER として扱う）
                    toJoin.add(app.getUserId());
                }
            }
            return List.copyOf(toJoin);
        }
    }

    /** 手順 1: 要求の各 ID が投影にあるか（無ければ 404 SUPPORTER_003）。申請者を要求の並び順（重複なし）で返す。 */
    private static List<Long> applicantIdsInRequestOrder(List<Long> requestedIds, ApplicantProjection projection) {
        Set<Long> applicantIds = new LinkedHashSet<>();
        for (Long id : requestedIds) {
            applicantIds.add(projection.userIdOf(id)
                    .orElseThrow(() -> new BusinessException(SupporterErrorCode.SUPPORTER_003)));
        }
        return List.copyOf(applicantIds);
    }

    /**
     * 手順 3: 投影にある申請行を IN の 1 本でロック読みし、要求の並び順に 1 件ずつ確定する。行が無ければ 404 {@code SUPPORTER_003}、
     * PENDING でなければ 409 {@code SUPPORTER_004}、同じ ID の 2 回目は 1 回目で処理する行なので 409 {@code SUPPORTER_004}。
     * 投影の申請者と一致しない行（申請者は作成後に変わらない前提の防御）も 404 にする。
     */
    private List<SupporterApplicationEntity> lockPendingApplicationsInRequestOrder(
            List<Long> requestedIds, String scopeType, Long scopeId, ApplicantProjection projection) {
        List<Long> projectedIds = requestedIds.stream().filter(projection::contains).distinct().toList();
        if (projectedIds.size() != new HashSet<>(requestedIds).size()) {
            throw new BusinessException(SupporterErrorCode.SUPPORTER_003);
        }
        Map<Long, SupporterApplicationEntity> lockedById = new HashMap<>();
        for (SupporterApplicationEntity app : applicationRepository.lockAllByIdInAndScope(projectedIds, scopeType, scopeId)) {
            lockedById.put(app.getId(), app);
        }
        Set<Long> seen = new HashSet<>();
        List<SupporterApplicationEntity> apps = new ArrayList<>(requestedIds.size());
        for (Long id : requestedIds) {
            SupporterApplicationEntity app = lockedById.get(id);
            if (app == null || !projection.userIdOf(id).filter(app.getUserId()::equals).isPresent()) {
                throw new BusinessException(SupporterErrorCode.SUPPORTER_003);
            }
            if (!seen.add(id) || app.getStatus() != SupporterApplicationStatus.PENDING) {
                throw new BusinessException(SupporterErrorCode.SUPPORTER_004);
            }
            apps.add(app);
        }
        return apps;
    }

    /**
     * 自己登録の関所の判定結果を外部応答に変換する（CMP-261010-1128 §2.1-4・§2.2。変換はこの一箇所）。拒否なら例外を投げ、許可なら
     * 限定公開かどうかを返す。限定公開の部外者には、メンバー限定・ブロック・受け入れ OFF の理由を区別させず 403 {@code VISIBILITY_001}
     * にする（{@code TEAM_073} を出さない）。
     *
     * @return 限定公開（申請可の段）への申請なら true、PUBLIC なら false
     */
    private static boolean toRestrictedOrThrow(String scopeType, SelfRegistrationDecision decision) {
        return switch (decision) {
            case NOT_FOUND -> throw new BusinessException(
                    "TEAM".equals(scopeType) ? TeamErrorCode.TEAM_001 : OrgErrorCode.ORG_001);
            case ARCHIVED, MEMBERS_ONLY, BLOCKED_RESTRICTED, DISABLED_RESTRICTED ->
                    throw new BusinessException(VisibilityErrorCode.VISIBILITY_001);
            case BLOCKED_PUBLIC -> throw new BusinessException(TeamErrorCode.TEAM_004);
            case DISABLED_PUBLIC -> throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_SUPPORTER_DISABLED);
            case ALLOW_RESTRICTED -> true;
            case ALLOW_PUBLIC -> false;
        };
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
}
