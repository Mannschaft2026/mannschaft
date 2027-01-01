package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.recruitment.RecruitmentDistributionTargetType;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentListingStatus;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.ApplyToRecruitmentRequest;
import com.mannschaft.app.recruitment.dto.CancelRecruitmentListingRequest;
import com.mannschaft.app.recruitment.dto.CancellationFeeEstimateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentListingResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentParticipantResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateUpdateRequest;
import com.mannschaft.app.recruitment.dto.UpdateRecruitmentListingRequest;
import com.mannschaft.app.recruitment.service.RecruitmentListingService.ListingAccessScope;
import com.mannschaft.app.recruitment.service.RecruitmentListingService.ListingReadScope;
import com.mannschaft.app.recruitment.service.RecruitmentTemplateService.TemplateAccessScope;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * recruitment の募集・参加者管理・テンプレート EP の<b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W5。認可（{@code AccessControlService}）と「403 か 404 か」の振り分けを
 * {@code @Transactional} の外へ出す。本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。
 * 流れは共通で「tx 本体 Service の readOnly な scope 解決（自ドメインのみ・素の読み取り）→ 認可 →
 * tx 本体（中で対象→親をたどり直し、FOR UPDATE は認可の後にだけ取る）」。Controller は本クラスだけを呼ぶ。
 * 名前を {@code *AccessService}・{@code *AccessGate} にしないのは、呼んだだけで認可シグナル扱いになり
 * 本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。W4 の金銭・制裁は
 * {@link RecruitmentMoneyFacade}（別クラス）。</p>
 *
 * <p>{@code ScopeConcealingAccessGate} の共通形は<b>使わない</b>。Gate は冒頭で SYSTEM_ADMIN を通すが、
 * 本クラスの対象 EP は是正前から SYSTEM_ADMIN を通していない（403 のまま。マスター裁可 2026-09-30）。
 * 許可経路では是正前と同じ判定クエリだけを発行し（管理者系は {@code isAdminOrAbove} 1 本、
 * テンプレート詳細は {@code isMember} 1 本）、追加の判定（SYSTEM_ADMIN・在籍）は拒否経路でだけ行う。</p>
 *
 * <h3>EP × 主体の応答表（status は HTTP。募集は R001、テンプレートは R313 を不在コードとする）</h3>
 * <pre>
 * 主体＼対象                         非公開物の書込 8EP        公開物(PUBLIC 公開中)の書込  GET DRAFT        テンプレ GET   テンプレ PATCH/archive
 * 部外者・他チームADMIN               404 R001                  403 C002                     404 R001         404 R313       404 R313
 * 同スコープ一般メンバー              403 C002                  403 C002                     403 R020         許可(200)      403 C002
 * スコープ管理者（user_roles）        許可                      許可                         許可             403 C002 ※    許可
 * 非メンバー/メンバー SYSTEM_ADMIN    403 C002                  403 C002                     403 R020         403 / 200      403 C002
 * 対象不在・論理削除・親だけ不在      404 R001                  404 R001                     404 R001         404 R313       404 R313
 * PERSONAL 募集（本人）               404 R001（publish・配信対象は是正前どおり tx 本体の判定）
 * PERSONAL 募集（部外者）             404 R001
 * PERSONAL 募集（SYSTEM_ADMIN）       404 R001（publish・配信対象のみ 403 C002）
 * ※ user_roles のみの ADMIN（在籍なし）のテンプレ GET は是正前から 403（isMember だけで判定。AC-3）。
 * </pre>
 * <p>状態判定（中止済み・公開範囲・締切など）はすべて認可の後（tx 本体）。拒否・不在では DB は 1 列も変わらない。</p>
 */
@Service
@RequiredArgsConstructor
public class RecruitmentListingFacade {

    private final RecruitmentListingService listingService;
    private final RecruitmentParticipantService participantService;
    private final RecruitmentTemplateService templateService;
    private final AccessControlService accessControlService;
    private final ContentVisibilityChecker visibilityChecker;
    /** 在籍・存在を知り得る者の判定に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycleQuery;

    // ===========================================
    // 募集の書込系
    // ===========================================

    /**
     * 募集を編集する。許可は募集スコープの ADMIN/DEPUTY_ADMIN（SYSTEM_ADMIN は不可）。
     *
     * @param listingId 募集 ID
     * @param userId    操作者
     * @param request   更新内容
     * @return 更新後の募集
     */
    public RecruitmentListingResponse update(Long listingId, Long userId, UpdateRecruitmentListingRequest request) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireListingAdmin(userId, scope, false);
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        request.withMutationScope(mutation);
        return listingService.update(listingId, userId, request);
    }

    /**
     * 募集を公開する（DRAFT → OPEN）。許可は {@link #update} と同じ。個人札の本人は是正前どおり tx 本体の判定へ進む。
     *
     * @param listingId 募集 ID
     * @param userId    操作者
     * @return 公開後の募集
     */
    public RecruitmentListingResponse publish(Long listingId, Long userId) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireListingAdmin(userId, scope, true);
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        try (var authorization = RecruitmentListingAuthorizedMutation.bindPublish(listingId, userId, mutation)) {
            return listingService.publish(listingId, userId);
        }
    }

    /**
     * 募集を主催者として中止する。許可は {@link #update} と同じ。
     *
     * @param listingId 募集 ID
     * @param userId    操作者
     * @param request   中止理由（任意）
     * @return 中止後の募集
     */
    public RecruitmentListingResponse cancel(Long listingId, Long userId, CancelRecruitmentListingRequest request) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireListingAdmin(userId, scope, false);
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        return listingService.cancelByAdmin(listingId, userId, request, mutation);
    }

    /**
     * 募集を論理削除する。許可は {@link #update} と同じ。
     *
     * @param listingId 募集 ID
     * @param userId    操作者
     */
    public void archive(Long listingId, Long userId) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireListingAdmin(userId, scope, false);
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        try (var authorization = RecruitmentListingAuthorizedMutation.bindArchive(listingId, userId, mutation)) {
            listingService.archive(listingId, userId);
        }
    }

    /**
     * 配信対象を取得する。許可は {@link #update} と同じ。個人札の本人は是正前どおり tx 本体の判定へ進む。
     *
     * @param listingId 募集 ID
     * @param userId    操作者
     * @return 配信対象
     */
    public List<RecruitmentDistributionTargetResponse> getDistributionTargets(Long listingId, Long userId) {
        requireListingAdminForRead(userId, listingService.resolveListingScope(listingId), true);
        return listingService.getDistributionTargets(listingId);
    }

    /**
     * 配信対象を設定する（全削除→再設定）。許可は {@link #getDistributionTargets} と同じ。
     *
     * @param listingId   募集 ID
     * @param userId      操作者
     * @param targetTypes 配信対象種別
     * @return 設定後の配信対象
     */
    public List<RecruitmentDistributionTargetResponse> setDistributionTargets(
            Long listingId, Long userId, List<RecruitmentDistributionTargetType> targetTypes) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireListingAdmin(userId, scope, true);
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        return listingService.setDistributionTargets(listingId, targetTypes, mutation);
    }

    /**
     * 参加者一覧を返す。許可は {@link #update} と同じ。認可は募集単位で 1 回（件数に依らない）。
     *
     * @param listingId 募集 ID
     * @param userId    操作者
     * @param pageable  ページ指定
     * @return 参加者のページ
     */
    public Page<RecruitmentParticipantResponse> listParticipants(Long listingId, Long userId, Pageable pageable) {
        requireListingAdminForRead(userId, listingService.resolveListingScope(listingId), false);
        return participantService.listParticipants(listingId, pageable);
    }

    /**
     * 出席を記録する。許可は {@link #update} と同じ。参加者の不在・他募集の参加者は認可の後（tx 本体）の 404。
     *
     * @param listingId     募集 ID
     * @param participantId 参加者 ID
     * @param userId        操作者
     * @return 更新後の参加者
     */
    public RecruitmentParticipantResponse markAttended(Long listingId, Long participantId, Long userId) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireListingAdmin(userId, scope, false);
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        return participantService.markAttended(listingId, participantId, userId, mutation);
    }

    // ===========================================
    // 募集の詳細・申込
    // ===========================================

    /**
     * 募集詳細を返す。下書きは作成者・スコープ管理者に限り、公開後の個人札は汎用詳細から返さない。
     * 下書き以外は既存の F00 可視性判定を使用する。
     */
    public RecruitmentListingResponse getListing(Long listingId, Long userId) {
        return readAfterAuthorization(listingId, userId,
                scope -> listingService.findAuthorizedListing(listingId, scope));
    }

    /** 募集詳細と同じ閲覧判定を通過した募集について、指定時刻のキャンセル料を試算する。 */
    public CancellationFeeEstimateResponse estimateCancellationFee(Long listingId, Long userId, LocalDateTime at) {
        return readAfterAuthorization(listingId, userId,
                scope -> listingService.estimateAuthorizedCancellationFee(listingId, scope, at));
    }

    private <T> T readAfterAuthorization(Long listingId, Long userId, Function<ListingReadScope, Optional<T>> read) {
        // 認可のあとに公開・スコープ等が変更されていた場合は、最新の判定材料で一度だけ判定し直す。
        for (int attempt = 0; attempt < 2; attempt++) {
            ListingReadScope scope = listingService.resolveListingReadScope(listingId);
            ListingAccessScope access = scope.access();
            if (access.status() == RecruitmentListingStatus.DRAFT) {
                requireDraftViewer(userId, access);
            } else {
                if (access.scopeType() == RecruitmentScopeType.PERSONAL) {
                    // 公開後の個人札は、市の公開 API でのみ閲覧者別の表示を返す。
                    throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
                }
                visibilityChecker.assertCanView(ReferenceType.RECRUITMENT_LISTING, listingId, userId);
            }
            Optional<T> result = read.apply(scope);
            if (result.isPresent()) {
                return result.get();
            }
        }
        throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
    }

    /**
     * 募集へ申し込む。可視性の判定を状態の判定（締切・下書き・中止）より前に置く。
     *
     * <p>募集を閲覧できず、かつスコープの在籍者・管理者でもない者には、状態に依らず不在と同一の 404
     * （{@code LISTING_NOT_FOUND}）。閲覧できない在籍者・管理者には、ファサードが是正前の応答（下書きは 409
     * {@code DRAFT_NOT_APPLICABLE}、それ以外は可視性の 403 {@code VISIBILITY_001}）を返す。tx 本体へ進むのは
     * 閲覧できる者（と個人札の本人）だけで、FOR UPDATE は tx 本体だけ（拒否の経路は募集の行をロックしない）。</p>
     *
     * @param listingId 募集 ID
     * @param userId    申込者
     * @param request   申込内容
     * @return 申込結果
     */
    public RecruitmentParticipantResponse apply(Long listingId, Long userId, ApplyToRecruitmentRequest request) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        boolean ownPersonalListing = scope.scopeType() == RecruitmentScopeType.PERSONAL
                && Objects.equals(scope.scopeId(), userId);
        if (!ownPersonalListing && !visibilityChecker.canView(ReferenceType.RECRUITMENT_LISTING, listingId, userId)) {
            // 閲覧できない。ここでは募集の行をロックせず、是正前の応答をファサードで決める（tx 本体へ進まない）。
            if (!isScopeInsider(userId, scope)) {
                throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
            }
            if (scope.status() == RecruitmentListingStatus.DRAFT) {
                // 是正前は状態の判定（下書き）が可視性の判定より先だった。
                throw new BusinessException(RecruitmentErrorCode.DRAFT_NOT_APPLICABLE);
            }
            // 是正前と同じ拒否（assertCanView: deny は VISIBILITY_001 の 403、不在は VISIBILITY_004 の 404）。
            visibilityChecker.assertCanView(ReferenceType.RECRUITMENT_LISTING, listingId, userId);
        }
        requireScopeAlive(mutation, RecruitmentErrorCode.LISTING_NOT_FOUND);
        request.withMutationScope(mutation);
        return participantService.apply(listingId, userId, request);
    }

    // ===========================================
    // テンプレート
    // ===========================================

    /**
     * テンプレート詳細を返す。許可はテンプレートスコープの在籍メンバー（{@code isMember} 1 本。SUPPORTER 含む）。
     *
     * @param templateId テンプレート ID
     * @param userId     閲覧者
     * @return テンプレート詳細
     */
    public RecruitmentTemplateResponse getTemplate(Long templateId, Long userId) {
        TemplateAccessScope scope = templateService.resolveTemplateScope(templateId);
        String accessScope = accessScopeName(scope.scopeType());
        // 在籍の判定は共通の門（非公開チーム MEMBERS_AND_ABOVE では正式メンバー以上だけ。在籍サポーターは通らない）。
        if (accessScope != null && scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            return templateService.getTemplate(templateId);
        }
        // 拒否: スコープ管理者（user_roles）は存在を知り得るので 403、それ以外は不在と同一の 404。
        // 非公開チームで在籍を失いロールだけが残った管理者・上限越えの在籍者は、存在を知り得る者に含めず 404（部外者と同一）。
        // Z-C1: 運営アカウント（SYSTEM_ADMIN）にだけ 403 で存在を知らせる特別扱いは除去した（404 になる）。
        if (accessScope != null && isAdminWithinCap(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
    }

    /**
     * テンプレートを編集する。許可はテンプレートスコープの ADMIN/DEPUTY_ADMIN（SYSTEM_ADMIN は不可）。
     *
     * @param templateId テンプレート ID
     * @param userId     操作者
     * @param request    更新内容
     * @return 更新後のテンプレート
     */
    public RecruitmentTemplateResponse updateTemplate(
            Long templateId, Long userId, RecruitmentTemplateUpdateRequest request) {
        TemplateAccessScope scope = templateService.resolveTemplateScope(templateId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireTemplateAdmin(userId, scope);
        requireScopeAlive(mutation, RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
        return templateService.update(templateId, request, mutation);
    }

    /**
     * テンプレートを論理削除（アーカイブ）する。許可は {@link #updateTemplate} と同じ。
     *
     * @param templateId テンプレート ID
     * @param userId     操作者
     */
    public void archiveTemplate(Long templateId, Long userId) {
        TemplateAccessScope scope = templateService.resolveTemplateScope(templateId);
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        requireTemplateAdmin(userId, scope);
        requireScopeAlive(mutation, RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
        templateService.archive(templateId, mutation);
    }

    // ===========================================
    // 共通
    // ===========================================

    private RecruitmentMutationScope readMutationScope(RecruitmentScopeType type, Long id) {
        ScopeLifecycleKind kind = RecruitmentMutationScope.lifecycleKind(type);
        long generation = kind == null ? 0L : scopeLifecycleLockService.readGeneration(kind, id);
        return new RecruitmentMutationScope(type, id, generation);
    }

    private void requireScopeAlive(RecruitmentMutationScope mutation, RecruitmentErrorCode notFound) {
        ScopeLifecycleKind kind = RecruitmentMutationScope.lifecycleKind(mutation.type());
        if (kind == null) {
            return;
        }
        boolean alive = (kind == ScopeLifecycleKind.TEAM
                ? teamLifecycleQuery.readCommittedState(mutation.id())
                : organizationLifecycleQuery.readCommittedState(mutation.id()))
                .filter(state -> !state.deleted())
                .isPresent();
        if (!alive) {
            throw new BusinessException(notFound);
        }
    }

    /**
     * 募集スコープの ADMIN/DEPUTY_ADMIN（user_roles）を要求する。是正前の {@code checkAdminOrAbove} と同じ判定
     * （{@code isAdminOrAbove} 1 本。SYSTEM_ADMIN は通さない）で、許可経路では追加のクエリを発行しない。
     *
     * <p>拒否時だけ追加の判定を行う。公開物（PUBLIC かつ公開中）は誰でも存在を知っているので 403、
     * それ以外はスコープ在籍者なら 403、越境は不在と同一の 404（Z-C1: 運営アカウントにだけ 403 で存在を知らせる特別扱いは除去）。
     * 個人札・GLOBAL は管理者判定の対象外（在籍の概念が無い）なので、不在と同一の 404 で隠す。
     * ただし {@code personalOwnerPasses} の EP（公開・配信対象）は、是正前と同じく本人は tx 本体の判定へ進める。</p>
     */
    private void requireListingAdmin(Long userId, ListingAccessScope scope, boolean personalOwnerPasses) {
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope == null) {
            if (personalOwnerPasses && scope.scopeType() == RecruitmentScopeType.PERSONAL) {
                if (Objects.equals(scope.scopeId(), userId) && Objects.equals(scope.createdBy(), userId)) {
                    return;
                }
            }
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        if (accessControlService.isAdminOrAbove(userId, scope.scopeId(), accessScope)) {
            return;
        }
        if (scope.isPublicObject()
                || scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
    }

    /**
     * 読み取り（参加者一覧・配信対象）用の管理者要求。書き込み専用の {@link #requireListingAdmin} を通したうえで、
     * 非公開チーム（MEMBERS_AND_ABOVE）の親チーム上限を AND する（CMP-261124-0159 PR-W9）。
     *
     * <p>在籍を失いロール（user_roles）だけが残った ADMIN/DEPUTY_ADMIN は上限越えとなり、部外者と同一の応答
     * （公開物なら 403 COMMON_002、それ以外は不在と同一の 404）にする。SYSTEM_ADMIN は管理者判定を通らないため従来どおり。</p>
     */
    private void requireListingAdminForRead(Long userId, ListingAccessScope scope, boolean personalOwnerPasses) {
        requireListingAdmin(userId, scope, personalOwnerPasses);
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope != null && scopeContentAccessGate.isBeyondTeamContentCap(userId, scope.scopeId(), accessScope)) {
            if (scope.isPublicObject()) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
    }

    /**
     * 下書き募集の閲覧者を判定する。是正前の判定（作成者または管理者。個人札は本人のみ）のまま、拒否時だけ
     * 403 と 404 を分ける。
     */
    private void requireDraftViewer(Long userId, ListingAccessScope scope) {
        boolean creator = Objects.equals(scope.createdBy(), userId);
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope == null) {
            if (scope.scopeType() == RecruitmentScopeType.PERSONAL) {
                if (creator && Objects.equals(scope.scopeId(), userId)) {
                    return;
                }
            }
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        // 下書きの中身は作成者・管理者にだけ見せるが、非公開チーム（MEMBERS_AND_ABOVE）では親チーム上限を AND する
        // （在籍を失った作成者・ロールだけが残った管理者にも下書きを見せない）。
        if ((creator || accessControlService.isAdminOrAbove(userId, scope.scopeId(), accessScope))
                // main #5590 が足した SYSTEM_ADMIN の上限免除は Z-C1 で撤去（SYSTEM_ADMIN はチーム・組織に入らない運用管理専用）。
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, scope.scopeId(), accessScope)) {
            return;
        }
        if (scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(RecruitmentErrorCode.DRAFT_VIEW_DENIED);
        }
        throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
    }

    /** 募集スコープの在籍者または管理者（user_roles）か。TEAM / ORGANIZATION 以外は在籍の概念が無いので false。 */
    private boolean isScopeInsider(Long userId, ListingAccessScope scope) {
        String accessScope = accessScopeName(scope.scopeType());
        return accessScope != null
                && (scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)
                || isAdminWithinCap(userId, scope.scopeId(), accessScope));
    }

    /**
     * ロール（user_roles）の ADMIN/DEPUTY_ADMIN で、かつ親チーム上限を越えない者か。非公開チーム（MEMBERS_AND_ABOVE）で
     * 在籍を失いロールだけが残った管理者は、募集・テンプレートの存在を知り得る者に含めない。
     */
    private boolean isAdminWithinCap(Long userId, Long scopeId, String accessScope) {
        return accessControlService.isAdminOrAbove(userId, scopeId, accessScope)
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, scopeId, accessScope);
    }

    /**
     * テンプレートスコープの ADMIN/DEPUTY_ADMIN（user_roles）を要求する。許可経路は {@code isAdminOrAbove} 1 本。
     * 拒否時だけ在籍者なら 403、それ以外は不在と同一の 404（Z-C1: 運営アカウントは 404）。
     */
    private void requireTemplateAdmin(Long userId, TemplateAccessScope scope) {
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope != null && accessControlService.isAdminOrAbove(userId, scope.scopeId(), accessScope)) {
            return;
        }
        if (accessScope != null
                && scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
    }

    /** AccessControlService に渡せるスコープ名。TEAM/ORGANIZATION 以外は null。 */
    private static String accessScopeName(RecruitmentScopeType scopeType) {
        if (scopeType == RecruitmentScopeType.TEAM || scopeType == RecruitmentScopeType.ORGANIZATION) {
            return scopeType.name();
        }
        return null;
    }
}
