package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.payment.escrow.ConnectChargeService;
import com.mannschaft.app.payment.escrow.EscrowSourceKind;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentListingStatus;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.CancellationPolicyResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentParticipantResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentUserPenaltyResponse;
import com.mannschaft.app.recruitment.dto.UpdateCancellationPolicyRequest;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * recruitment の金銭・制裁 6 EP の <b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W4。認可（{@code AccessControlService}・受取先判定）を {@code @Transactional} の外へ出す。
 * 本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。流れは共通で
 * 「tx 本体 Service の readOnly な scope 解決（自ドメインのみ）→ 認可 → tx 本体（中で対象→親→スコープをたどり直す）」。
 * Controller は本クラスだけを呼ぶ。名前を {@code *AccessService}・{@code *AccessGate} にしないのは、
 * 呼んだだけで認可シグナル扱いになり本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。</p>
 *
 * <p>{@code ScopeConcealingAccessGate} の共通形（{@code requireAdminOrConceal} 等）は<b>使わない</b>。
 * Gate は冒頭で SYSTEM_ADMIN を通すが、本クラスの対象 EP は是正前から SYSTEM_ADMIN を通していない
 * （lift・confirm・policy は 403 のまま、waive は是正前から許可。マスター裁可 2026-09-30）。
 * 許可経路では是正前と同じ判定クエリだけを発行し（管理者系は {@code isAdminOrAbove} 1 本、免除は受取先判定 1 本）、
 * 追加の判定（SYSTEM_ADMIN・在籍）は拒否経路でだけ行う。</p>
 *
 * <h3>EP × 主体の応答表（status は HTTP、コードは error.code）</h3>
 * <pre>
 * 主体＼EP                    waive              lift             confirm ※        policy GET/PATCH/archive
 * 部外者・他チームADMIN        404 COMMON_005     404 R310         404 R001         404 R001
 * 同スコープ一般メンバー       403 COMMON_002     403 COMMON_002   403 COMMON_002   403 COMMON_002
 * 権限なしの DEPUTY_ADMIN      403 COMMON_002     許可             403 COMMON_002   許可
 * スコープ管理者               403(受取側でない)  許可             許可             許可
 * user_roles のみの ADMIN      403 COMMON_002     許可             404 R001         許可
 * 債務者本人（非在籍）         403 COMMON_002     404 R310         404 R001         404 R001
 * 受取側の精算管理者           許可               -                -                -
 * 非メンバー SYSADMIN          許可（是正前から）  403 COMMON_002   404 R001         403 COMMON_002
 * 対象不在・親だけ不在         404 COMMON_005     404 R310         404 R001         404 R001
 * ※ confirm は CMP-261217-1436 で募集管理の門（ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつ在籍中）に揃えた。
 *   拒否の書き分けは是正前のまま（Q6）: 在籍者は 403 COMMON_002、それ以外（部外者・在籍していない ADMIN）は 404 R001。
 *   参加者は公開物ではないので、公開中の募集でも越境は 404（W4 の契約）。SYSTEM_ADMIN にだけ 403 で存在を知らせる
 *   特別扱い（isSystemAdmin）は §3.6 に従い外した（非所属の SYSTEM_ADMIN は部外者と同じ 404）。
 *   lift・policy は別件（キャンセル規定・ペナルティ）で変えていない。
 * </pre>
 * <p>状態判定（解除済み・CONFIRMED・PAID・テンプレートでない等）はすべて認可の後（tx 本体）。
 * 拒否・不在では DB は 1 列も変わらない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecruitmentMoneyFacade {

    private final RecruitmentCancellationFeeWaiveService waiveService;
    private final RecruitmentPenaltyService penaltyService;
    private final RecruitmentListingService listingService;
    private final RecruitmentCancellationPolicyService policyService;
    private final AccessControlService accessControlService;
    private final ConnectChargeService connectChargeService;
    /** 在籍・存在を知り得る者の判定に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycleQuery;
    /** 募集管理の門（申込確定の許可。CMP-261217-1436）。 */
    private final RecruitmentManageAccessGate manageAccessGate;

    // ===========================================
    // キャンセル料の免除
    // ===========================================

    /**
     * キャンセル料を免除する。許可は「受取先側の精算管理者」または SYSTEM_ADMIN のみ。
     *
     * <p>拒否時、操作者が記録の存在を知り得る者（債務者本人・募集スコープの在籍者・user_roles の ADMIN/DEPUTY_ADMIN）
     * なら 403（{@code COMMON_002}）、それ以外は不在と同一の 404（{@code COMMON_005}）。</p>
     *
     * @param recordId    記録 ID
     * @param actorUserId 操作者
     * @param reason      免除理由
     */
    public void waive(Long recordId, Long actorUserId, String reason) {
        // 本文の形式検査は存在判定より前・ID 非依存（是正前と同じ順序）。
        RecruitmentCancellationFeeWaiveService.validateReason(reason);
        RecruitmentCancellationFeeWaiveService.WaiveTarget target = waiveService.resolveWaiveTarget(recordId);

        // 受取先の判定は payment ドメインへ委ね、recruitment から escrow を直接読まない（§3.4・§10.2）。
        boolean payeeSide = connectChargeService.isPayeeSettlementManager(
                EscrowSourceKind.RECRUITMENT, target.listingId(), target.participantId(), actorUserId);
        if (!payeeSide && !accessControlService.isSystemAdmin(actorUserId)) {
            log.warn("F03.11.1 免除の権限が無い呼び出しを拒否: recordId={}, actorUserId={}", recordId, actorUserId);
            throw waiveDenial(target, actorUserId);
        }
        waiveService.waive(recordId, actorUserId, reason, payeeSide);
    }

    /** 免除の拒否。存在を知り得る者だけ 403、それ以外は不在と同一の 404（拒否経路でだけ追加の判定を行う）。 */
    private BusinessException waiveDenial(
            RecruitmentCancellationFeeWaiveService.WaiveTarget target, Long actorUserId) {
        if (actorUserId != null && actorUserId.equals(target.debtorUserId())) {
            return new BusinessException(CommonErrorCode.COMMON_002);
        }
        Optional<RecruitmentCancellationFeeWaiveService.ListingScope> scope =
                waiveService.resolveListingScope(target.listingId());
        if (scope.isEmpty()) {
            // 親（募集）が論理削除済み: スコープを解けない者には存在を明かさない。
            return new BusinessException(CommonErrorCode.COMMON_005);
        }
        String accessScope = accessScopeName(scope.get().scopeType());
        // 在籍の判定は共通の門。非公開チーム（MEMBERS_AND_ABOVE）で在籍を失いロールだけが残った管理者・上限越えの在籍者は、
        // 記録の存在を知り得る者に含めず不在と同一の 404 にする。
        if (accessScope != null
                && (scopeContentAccessGate.canAccessScopeContent(actorUserId, scope.get().scopeId(), accessScope)
                || (accessControlService.isAdminOrAbove(actorUserId, scope.get().scopeId(), accessScope)
                && !scopeContentAccessGate.isBeyondTeamContentCap(
                        actorUserId, scope.get().scopeId(), accessScope)))) {
            return new BusinessException(CommonErrorCode.COMMON_002);
        }
        return new BusinessException(CommonErrorCode.COMMON_005);
    }

    // ===========================================
    // ペナルティの手動解除
    // ===========================================

    /**
     * ペナルティを手動解除する。許可は発動元設定のスコープの ADMIN/DEPUTY_ADMIN（user_roles 判定。SYSTEM_ADMIN は不可）。
     *
     * @param pathScopeType パスの scopeType
     * @param pathScopeId   パスの scopeId
     * @param penaltyId     ペナルティ ID
     * @param adminUserId   操作者
     * @return 解除後のペナルティ
     */
    public RecruitmentUserPenaltyResponse liftPenalty(
            String pathScopeType, Long pathScopeId, Long penaltyId, Long adminUserId) {
        RecruitmentPenaltyService.LiftScope scope =
                penaltyService.resolveLiftScope(pathScopeType, pathScopeId, penaltyId);
        requireScopeAdmin(adminUserId, scope.scopeType(), scope.scopeId(), RecruitmentErrorCode.PENALTY_NOT_FOUND);
        return toPenaltyResponse(penaltyService.liftPenalty(penaltyId, adminUserId));
    }

    /** Entity を Service の公開 API に出さないため、Facade 内で DTO へ変換する（D-1 API 境界）。 */
    private static RecruitmentUserPenaltyResponse toPenaltyResponse(RecruitmentUserPenaltyEntity entity) {
        return new RecruitmentUserPenaltyResponse(
                entity.getId(),
                entity.getUserId(),
                entity.getScopeType() != null ? entity.getScopeType().name() : null,
                entity.getScopeId(),
                entity.getPenaltyType(),
                entity.getStartedAt() != null ? entity.getStartedAt().toString() : null,
                entity.getExpiresAt() != null ? entity.getExpiresAt().toString() : null,
                entity.getLiftedAt() != null ? entity.getLiftedAt().toString() : null,
                entity.getLiftReason() != null ? entity.getLiftReason().name() : null,
                entity.isActive(),
                entity.getCreatedAt() != null ? entity.getCreatedAt().toString() : null
        );
    }

    // ===========================================
    // 申込確定
    // ===========================================

    /**
     * 参加者の申込を確定する。許可は募集スコープ（TEAM/ORGANIZATION）を管理できる人（{@link RecruitmentManageAccessGate}:
     * ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつ在籍中。SYSTEM_ADMIN は不可。CMP-261217-1436）。
     *
     * <p>拒否は在籍者なら 403 {@code COMMON_002}、それ以外は不在と同一の 404 {@code LISTING_NOT_FOUND}（参加者は公開物では
     * ないので、公開中の募集でも越境は 404）。FOR UPDATE は認可の後（tx 本体）だけ。
     * 部外者の要求は他テナントの行をロックしない。</p>
     *
     * @param listingId     パスの募集 ID
     * @param participantId 参加者 ID
     * @param adminId       操作者
     * @return 確定後の参加者
     */
    public RecruitmentParticipantResponse confirmApplication(Long listingId, Long participantId, Long adminId) {
        RecruitmentListingService.ConfirmScope scope = listingService.resolveConfirmScope(listingId, participantId);
        ScopeLifecycleKind kind = lifecycleKind(scope.scopeType());
        long generation = scopeLifecycleLockService.readGeneration(kind, scope.scopeId());
        requireListingManager(adminId, scope);
        requireScopeAlive(scope.scopeType(), scope.scopeId());
        return listingService.confirmApplication(listingId, participantId, adminId,
                new RecruitmentMutationScope(scope.scopeType(), scope.scopeId(), generation));
    }

    // ===========================================
    // キャンセルポリシー
    // ===========================================

    /**
     * ポリシー詳細を返す。許可はポリシースコープの ADMIN/DEPUTY_ADMIN（SYSTEM_ADMIN は不可）。
     *
     * @param policyId ポリシー ID
     * @param userId   操作者
     * @return ポリシー詳細
     */
    public CancellationPolicyResponse getPolicy(Long policyId, Long userId) {
        RecruitmentCancellationPolicyService.PolicyScope scope = policyService.resolvePolicyScope(policyId);
        requireScopeAdmin(userId, scope.scopeType(), scope.scopeId(), RecruitmentErrorCode.LISTING_NOT_FOUND);
        return policyService.getPolicy(policyId);
    }

    /**
     * ポリシーを編集する（テンプレートのみ）。許可は {@link #getPolicy} と同じ。
     *
     * @param policyId ポリシー ID
     * @param userId   操作者
     * @param request  更新内容
     * @return 更新後のポリシー
     */
    public CancellationPolicyResponse updatePolicy(
            Long policyId, Long userId, UpdateCancellationPolicyRequest request) {
        PolicyMutationScope mutation = readPolicyMutationScope(policyId);
        var scope = mutation.scope();
        requireScopeAdmin(userId, scope.scopeType(), scope.scopeId(), RecruitmentErrorCode.LISTING_NOT_FOUND);
        requireScopeAlive(scope.scopeType(), scope.scopeId());
        return policyService.updatePolicy(policyId, request, scope, mutation.generation());
    }

    /**
     * ポリシーを論理削除する。許可は {@link #getPolicy} と同じ。
     *
     * @param policyId ポリシー ID
     * @param userId   操作者
     */
    public void archivePolicy(Long policyId, Long userId) {
        PolicyMutationScope mutation = readPolicyMutationScope(policyId);
        var scope = mutation.scope();
        requireScopeAdmin(userId, scope.scopeType(), scope.scopeId(), RecruitmentErrorCode.LISTING_NOT_FOUND);
        requireScopeAlive(scope.scopeType(), scope.scopeId());
        policyService.archivePolicy(policyId, scope, mutation.generation());
    }

    /** 対応スコープの論理削除世代を認可より先に記録する。 */
    private PolicyMutationScope readPolicyMutationScope(Long policyId) {
        RecruitmentCancellationPolicyService.PolicyScope scope = policyService.resolvePolicyScope(policyId);
        long generation = accessScopeName(scope.scopeType()) == null ? 0L
                : scopeLifecycleLockService.readGeneration(lifecycleKind(scope.scopeType()), scope.scopeId());
        return new PolicyMutationScope(scope, generation);
    }

    /** 認可後、所有ドメインの PRIMARY で親スコープの生存を確かめる。 */
    private void requireScopeAlive(RecruitmentScopeType scopeType, Long scopeId) {
        ScopeLifecycleKind kind = lifecycleKind(scopeType);
        boolean alive = (kind == ScopeLifecycleKind.TEAM
                ? teamLifecycleQuery.readCommittedState(scopeId)
                : organizationLifecycleQuery.readCommittedState(scopeId))
                .filter(state -> !state.deleted()).isPresent();
        if (!alive) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
    }

    /** ポリシーのスコープと認可前の論理削除世代。 */
    private record PolicyMutationScope(RecruitmentCancellationPolicyService.PolicyScope scope, long generation) {
    }

    // ===========================================
    // 共通
    // ===========================================

    /**
     * スコープの ADMIN/DEPUTY_ADMIN（user_roles）を要求する。是正前の {@code checkAdminOrAbove} と同じ判定
     * （{@code isAdminOrAbove} 1 本。SYSTEM_ADMIN は通さない）で、許可経路では追加のクエリを発行しない。
     *
     * <p>拒否時だけ追加の判定を行う: SYSTEM_ADMIN または在籍者は存在を知り得るので 403（{@code COMMON_002}）、
     * それ以外（越境）は対象リソースの不在コードで 404。スコープが TEAM/ORGANIZATION でない
     * （PERSONAL・GLOBAL）場合は在籍判定の列挙値に無いので、管理者判定も在籍判定もせず不在扱いにする
     * （{@code ScopeType.valueOf} の例外で 500 にしない）。</p>
     */
    private void requireScopeAdmin(
            Long userId, RecruitmentScopeType scopeType, Long scopeId, ErrorCode notFoundCode) {
        String accessScope = accessScopeName(scopeType);
        if (accessScope != null && accessControlService.isAdminOrAbove(userId, scopeId, accessScope)) {
            return;
        }
        if (accessControlService.isSystemAdmin(userId)
                || (accessScope != null && scopeContentAccessGate.canAccessScopeContent(userId, scopeId, accessScope))) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(notFoundCode);
    }

    /**
     * 申込確定の認可（CMP-261217-1436）。募集管理の門が真なら許可。拒否時だけ追加の判定を行い、在籍者
     * （{@code ScopeContentAccessGate#canAccessScopeContent}）なら 403 {@code COMMON_002}、それ以外は 404 {@code LISTING_NOT_FOUND}。
     * 募集が下書き（DRAFT）のときは、下書きを見られる人（在籍中の作成者本人）だけ 403、在籍者でも見られない人は 404
     * （CMP-261217-1435 マスター御裁可）。SYSTEM_ADMIN の判定は呼ばない（§3.6: 非所属の SYSTEM_ADMIN は部外者と同一の応答）。
     */
    private void requireListingManager(Long userId, RecruitmentListingService.ConfirmScope scope) {
        if (manageAccessGate.canManage(userId, scope.scopeType(), scope.scopeId())) {
            return;
        }
        if (scope.status() == RecruitmentListingStatus.DRAFT) {
            if (java.util.Objects.equals(scope.createdBy(), userId)
                    && manageAccessGate.isInScopeForOwnDraft(userId, scope.scopeType(), scope.scopeId())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope != null && scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
    }

    /** 論理削除の世代を持つスコープに限る。非対応の種別は従来と同じ不在応答。 */
    private static ScopeLifecycleKind lifecycleKind(RecruitmentScopeType scopeType) {
        if (scopeType == RecruitmentScopeType.TEAM) {
            return ScopeLifecycleKind.TEAM;
        }
        if (scopeType == RecruitmentScopeType.ORGANIZATION) {
            return ScopeLifecycleKind.ORGANIZATION;
        }
        throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
    }

    /** AccessControlService に渡せるスコープ名。TEAM/ORGANIZATION 以外は null。 */
    private static String accessScopeName(RecruitmentScopeType scopeType) {
        if (scopeType == RecruitmentScopeType.TEAM || scopeType == RecruitmentScopeType.ORGANIZATION) {
            return scopeType.name();
        }
        return null;
    }
}
