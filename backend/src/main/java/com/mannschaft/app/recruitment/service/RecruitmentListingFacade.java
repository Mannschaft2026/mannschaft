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
import com.mannschaft.app.recruitment.dto.CreateFromTemplateRequest;
import com.mannschaft.app.recruitment.dto.CreateRecruitmentListingRequest;
import com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentListingResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentListingSummaryResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentParticipantResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentTemplateCreateRequest;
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
 * 本クラスの対象 EP は是正前から SYSTEM_ADMIN を通していない（マスター裁可 2026-09-30・Z-C1）。
 * 管理の許可は募集管理の門 {@link RecruitmentManageAccessGate}（ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつ在籍中。
 * CMP-261217-1436）だけで決め、追加の判定（在籍者か）は拒否経路でだけ行う。テンプレート詳細は在籍の判定 1 本。</p>
 *
 * <h3>EP × 主体の応答表（status は HTTP。募集は R001、テンプレートは R313 を不在コードとする）</h3>
 * <pre>
 * 主体＼対象                         非公開物の書込 9EP※4      公開物(PUBLIC 公開中)の書込  DRAFT の閲覧※3   テンプレ GET   テンプレ PATCH/archive  作成 3EP
 * 部外者・他チームADMIN               404 R001                  403 C002                     404 R001         404 R313       404 R313                403 C002
 * 在籍していない ADMIN（user_roles）  404 R001                  403 C002                     404 R001         ※2             404 R313                403 C002
 * 同スコープ一般メンバー・SUPPORTER   403 C002                  403 C002                     404 R001         許可(200)      403 C002                403 C002
 * 権限なしの DEPUTY_ADMIN             403 C002                  403 C002                     404 R001         許可(200)      403 C002                403 C002
 * 在籍中の作成者本人（権限なしでも）  403 C002                  403 C002                     自分の下書きは許可 許可(200)    403 C002                403 C002
 * ADMIN・権限ありの DEPUTY_ADMIN      許可                      許可                         許可             許可(200)      許可                    許可
 * 非メンバー SYSTEM_ADMIN             404 R001                  403 C002                     404 R001         404 R313       404 R313                403 C002
 * 対象不在・論理削除・親だけ不在      404 R001                  404 R001                     404 R001         404 R313       404 R313                -
 * PERSONAL 募集（本人）               404 R001（publish・配信対象は是正前どおり tx 本体の判定）
 * PERSONAL 募集（部外者・SYSTEM_ADMIN）404 R001（戦役 Z-C1 で publish・配信対象の SYSTEM_ADMIN だけ 403 だった特別扱いを除去済み。
 *                                    RecruitmentListingTemplateScopeContractIT#PERSONAL募集のSYSTEM_ADMIN が全 EP の 404 を固定）
 * ※1 書込 9EP = PATCH・publish・cancel・archive・配信対象 GET/PUT・参加者一覧・出席（本クラス）＋申込確定（{@link RecruitmentMoneyFacade}）。
 *     作成 3EP = 募集の作成・テンプレートからの作成・テンプレートの作成（CMP-261217-1436 で tx 本体から認可を移した）。
 * ※2 テンプレート詳細の判定は変えていない（在籍の判定 1 本）。
 * ※3 DRAFT の閲覧 = 詳細・キャンセル料の試算・申込（CMP-261217-1435）。見られるのは募集を管理できる人（{@link RecruitmentManageAccessGate}）と
 *     在籍中の作成者本人だけで、見られない人には存在しない ID と同じ 404 R001（旧: メンバーに 403 R020・申込に 409 R103）。
 *     見られる人の申込は状態の判定の 409 R103。チーム・組織の一覧（{@link #listByScope}）も同じ範囲で下書きを絞る。
 * ※4 非公開物が下書き（DRAFT）のときは、在籍者でも下書きを見られない人には 404 R001（403 C002 は見られる作成者本人だけ。
 *     CMP-261217-1435 マスター御裁可）。上の表の「403 C002」は下書き以外の非公開物の応答。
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
    /** 募集管理の門（ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつ在籍中。CMP-261217-1436）。 */
    private final RecruitmentManageAccessGate manageAccessGate;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycleQuery;

    // ===========================================
    // 一覧（CMP-261217-1435: 下書きの閲覧範囲を tx の外で判定する）
    // ===========================================

    /**
     * スコープ（TEAM / ORGANIZATION）の募集一覧を返す。閲覧には共通の門（在籍と親チーム上限。是正前どおり、拒否は
     * 403 {@code COMMON_002}）を通す。下書き（DRAFT）は、募集を管理できる人（{@link RecruitmentManageAccessGate}）には
     * すべて、在籍中の作成者本人には自分のものだけを含め、それ以外は件数（totalElements）にも数えない。
     *
     * <p>判定はすべてここ（tx の外）で行い、結果（管理できるか・下書きを含めてよい作成者）を tx 本体へ渡す（D-3T）。
     * 作成者の在籍は詳細（{@link #getListing}）と同じ判定（{@link RecruitmentManageAccessGate#isInScopeForOwnDraft}）で、
     * 一覧と詳細の範囲を揃える。</p>
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @param userId    閲覧者
     * @param status    状態の絞り込み（null なら全状態）
     * @param pageable  ページ指定
     * @return 閲覧者が見られる募集のページ
     */
    public Page<RecruitmentListingSummaryResponse> listByScope(
            RecruitmentScopeType scopeType, Long scopeId, Long userId, String status, Pageable pageable) {
        String accessScope = accessScopeName(scopeType);
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, accessScope);
        boolean manager = manageAccessGate.canManage(userId, scopeType, scopeId);
        Long draftOwnerId = !manager && manageAccessGate.isInScopeForOwnDraft(userId, scopeType, scopeId) ? userId : null;
        return listingService.listByScope(scopeType, scopeId, status, manager, draftOwnerId, pageable);
    }

    // ===========================================
    // 作成系（CMP-261217-1436: 認可を tx 本体から移した）
    // ===========================================

    /**
     * 募集を作成する（DRAFT）。許可はスコープ（TEAM / ORGANIZATION）を管理できる人（{@link RecruitmentManageAccessGate}）。
     * 拒否は対象 ID を持たない作成なので一律 403 {@code COMMON_002}（部外者・在籍していない ADMIN・SYSTEM_ADMIN も同じ）。
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @param userId    操作者
     * @param request   作成内容
     * @return 作成した募集
     */
    public RecruitmentListingResponse create(
            RecruitmentScopeType scopeType, Long scopeId, Long userId, CreateRecruitmentListingRequest request) {
        requireScopeManager(userId, scopeType, scopeId);
        return listingService.create(scopeType, scopeId, userId, request);
    }

    /**
     * テンプレートから募集を作成する。許可は {@link #create} と同じ（テンプレートの存在判定は認可の後・tx 本体）。
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @param userId    操作者
     * @param request   テンプレートと上書き内容
     * @return 作成した募集
     */
    public RecruitmentListingResponse createFromTemplate(
            RecruitmentScopeType scopeType, Long scopeId, Long userId, CreateFromTemplateRequest request) {
        requireScopeManager(userId, scopeType, scopeId);
        return listingService.createFromTemplate(scopeType, scopeId, userId, request);
    }

    /**
     * テンプレートを作成する。許可は {@link #create} と同じ（Q8: テンプレートも MANAGE_RECRUITMENTS に揃える）。
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @param userId    操作者
     * @param request   作成内容
     * @return 作成したテンプレート
     */
    public RecruitmentTemplateResponse createTemplate(
            RecruitmentScopeType scopeType, Long scopeId, Long userId, RecruitmentTemplateCreateRequest request) {
        requireScopeManager(userId, scopeType, scopeId);
        return templateService.create(scopeType, scopeId, userId, request);
    }

    // ===========================================
    // 募集の書込系
    // ===========================================

    /**
     * 募集を編集する。許可は募集スコープを管理できる人（{@link RecruitmentManageAccessGate}。SYSTEM_ADMIN は不可）。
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
        requireListingAdmin(userId, listingService.resolveListingScope(listingId), true);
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
        requireListingAdmin(userId, listingService.resolveListingScope(listingId), false);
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
     * 募集詳細を返す。下書き（DRAFT）は募集を管理できる人と在籍中の作成者本人だけ（{@link #requireDraftViewer}）。
     * 個人札は公開後を返さない。キャンセル料の試算もこの判定を再利用する。
     *
     * <p>下書きを見られない人には、在籍者・SYSTEM_ADMIN を含めて不在と同一の 404（{@code LISTING_NOT_FOUND}）を返す
     * （CMP-261217-1435。旧: 在籍者に 403 {@code DRAFT_VIEW_DENIED} で存在を知らせていた）。
     * 限定公開の非 DRAFT の可視性（F00 の 403 / 404）は範囲外で、是正前の判定に委ねる。判定のあとの読み取りは
     * {@link #readAfterAuthorization}（認可の後に状態が変わっていれば最新の材料で一度だけ判定し直す）。</p>
     *
     * @param listingId 募集 ID
     * @param userId    閲覧者
     * @return 募集詳細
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
     * <p>チーム・組織の下書き（DRAFT）は詳細と同じ判定（{@link #requireDraftViewer}）を先に行い、見られない人には
     * 不在と同一の 404（{@code LISTING_NOT_FOUND}）、見られる人には状態の判定の 409 {@code DRAFT_NOT_APPLICABLE} を
     * ここで返す（CMP-261217-1435。F00 の可視性は下書きの作成者・SYSTEM_ADMIN を通すため、それより前に置く）。
     * 下書き以外で募集を閲覧できず、かつスコープの在籍者・管理者でもない者には、状態に依らず不在と同一の 404。
     * 閲覧できない在籍者・管理者には可視性の 403 {@code VISIBILITY_001}（是正前どおり）。tx 本体へ進むのは
     * 閲覧できる者（と個人札の本人）だけで、FOR UPDATE は tx 本体だけ（拒否の経路は募集の行をロックしない）。</p>
     *
     * @param listingId 募集 ID
     * @param userId    申込者
     * @param request   申込内容
     * @return 申込結果
     */
    public RecruitmentParticipantResponse apply(Long listingId, Long userId, ApplyToRecruitmentRequest request) {
        ListingAccessScope scope = listingService.resolveListingScope(listingId);
        if (scope.status() == RecruitmentListingStatus.DRAFT && accessScopeName(scope.scopeType()) != null) {
            // 下書きの存在は、見られる人にだけ状態の判定（409）で知らせる。見られない人は requireDraftViewer が 404。
            requireDraftViewer(userId, scope);
            throw new BusinessException(RecruitmentErrorCode.DRAFT_NOT_APPLICABLE);
        }
        RecruitmentMutationScope mutation = readMutationScope(scope.scopeType(), scope.scopeId());
        boolean ownPersonalListing = scope.scopeType() == RecruitmentScopeType.PERSONAL
                && Objects.equals(scope.scopeId(), userId);
        if (!ownPersonalListing && !visibilityChecker.canView(ReferenceType.RECRUITMENT_LISTING, listingId, userId)) {
            // 閲覧できない。ここでは募集の行をロックせず、是正前の応答をファサードで決める（tx 本体へ進まない）。
            if (!isScopeInsider(userId, scope)) {
                throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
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
     * テンプレートを編集する。許可はテンプレートスコープを管理できる人（{@link RecruitmentManageAccessGate}。SYSTEM_ADMIN は不可）。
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
     * 募集スコープを管理できる人（{@link RecruitmentManageAccessGate#canManage}: ADMIN か MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、
     * かつ在籍中。CMP-261217-1436）を要求する。SYSTEM_ADMIN は通さない。許可経路では門の判定だけを発行する。
     *
     * <p>門が在籍を要求するので、読み取り（参加者一覧・配信対象）に親チーム上限を AND していた旧来の追加判定
     * （CMP-261124-0159 PR-W9 の {@code requireListingAdminForRead}）は不要になった（MEMBER 種別の在籍者は上限を越えない）。
     * 在籍を失ってロールだけ残った ADMIN は、読み取り・書き込みとも部外者と同一の応答になる。</p>
     *
     * <p>拒否時だけ追加の判定を行う。下書き（DRAFT）は下書きを見られる人（在籍中の作成者本人）だけ 403、それ以外は
     * 在籍者でも不在と同一の 404（CMP-261217-1435）。公開物（PUBLIC かつ公開中）は誰でも存在を知っているので 403、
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
        if (manageAccessGate.canManage(userId, scope.scopeType(), scope.scopeId())) {
            return;
        }
        if (scope.status() == RecruitmentListingStatus.DRAFT) {
            // CMP-261217-1435（マスター御裁可）: 下書きは見られる人（在籍中の作成者本人）にだけ 403 で拒否を伝え、
            // 見られない人（在籍者・SYSTEM_ADMIN を含む）には存在しない ID と同じ 404 を返す（書き込み・管理系でも存在を隠す）。
            if (Objects.equals(scope.createdBy(), userId)
                    && manageAccessGate.isInScopeForOwnDraft(userId, scope.scopeType(), scope.scopeId())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        if (scope.isPublicObject()
                || scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
    }

    /**
     * 下書き募集の閲覧者を要求する（CMP-261217-1435。マスター御裁可）。見られるのは次の人だけで、それ以外は在籍者・
     * SYSTEM_ADMIN を含めて不在と同一の 404（{@code LISTING_NOT_FOUND}）。
     * <ul>
     *   <li>募集を管理できる人（{@link RecruitmentManageAccessGate#canManage}: 在籍中の ADMIN、MANAGE_RECRUITMENTS を持つ
     *       在籍中の DEPUTY_ADMIN）。</li>
     *   <li>在籍中の作成者本人（{@link RecruitmentManageAccessGate#isInScopeForOwnDraft}。管理の権限を失っていても、
     *       自分の下書きは見るだけ可）。</li>
     *   <li>個人札（PERSONAL）は本人（作成者かつスコープ本人）だけ（是正前どおり）。GLOBAL は誰も見られない。</li>
     * </ul>
     * <p>判定は tx の外（本クラス）で行う。SYSTEM_ADMIN の判定は呼ばない（§3.6）。</p>
     */
    private void requireDraftViewer(Long userId, ListingAccessScope scope) {
        boolean creator = Objects.equals(scope.createdBy(), userId);
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope == null) {
            if (scope.scopeType() == RecruitmentScopeType.PERSONAL
                    && creator && Objects.equals(scope.scopeId(), userId)) {
                return;
            }
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        if (manageAccessGate.canManage(userId, scope.scopeType(), scope.scopeId())) {
            return;
        }
        if (creator && manageAccessGate.isInScopeForOwnDraft(userId, scope.scopeType(), scope.scopeId())) {
            return;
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
     * テンプレートスコープを管理できる人（{@link RecruitmentManageAccessGate#canManage}。CMP-261217-1436 Q8）を要求する。
     * 拒否時だけ在籍者なら 403、それ以外（在籍していない ADMIN・SYSTEM_ADMIN を含む）は不在と同一の 404（Z-C1）。
     */
    private void requireTemplateAdmin(Long userId, TemplateAccessScope scope) {
        String accessScope = accessScopeName(scope.scopeType());
        if (accessScope != null && manageAccessGate.canManage(userId, scope.scopeType(), scope.scopeId())) {
            return;
        }
        if (accessScope != null
                && scopeContentAccessGate.canAccessScopeContent(userId, scope.scopeId(), accessScope)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(RecruitmentErrorCode.TEMPLATE_NOT_FOUND);
    }

    /**
     * 作成系（対象 ID を持たない）の認可。スコープを管理できる人でなければ一律 403 {@code COMMON_002}
     * （是正前の {@code checkAdminOrHasPermissionInScope} と同じ応答。在籍していない ADMIN も 403 になる）。
     */
    private void requireScopeManager(Long userId, RecruitmentScopeType scopeType, Long scopeId) {
        if (!manageAccessGate.canManage(userId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** AccessControlService に渡せるスコープ名。TEAM/ORGANIZATION 以外は null。 */
    private static String accessScopeName(RecruitmentScopeType scopeType) {
        if (scopeType == RecruitmentScopeType.TEAM || scopeType == RecruitmentScopeType.ORGANIZATION) {
            return scopeType.name();
        }
        return null;
    }
}
