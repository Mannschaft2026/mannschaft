package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.market.MarketErrorCode;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentDistributionTargetType;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentListingStatus;
import com.mannschaft.app.recruitment.RecruitmentMapper;
import com.mannschaft.app.recruitment.RecruitmentParticipantStatus;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.RecruitmentVisibility;
import com.mannschaft.app.recruitment.dto.CancelRecruitmentListingRequest;
import com.mannschaft.app.recruitment.dto.CreateFromTemplateRequest;
import com.mannschaft.app.recruitment.dto.CreateRecruitmentListingRequest;
import com.mannschaft.app.recruitment.dto.RecruitmentFeedItemResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentListingResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentListingSummaryResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentParticipantResponse;
import com.mannschaft.app.recruitment.dto.UpdateRecruitmentListingRequest;
import com.mannschaft.app.recruitment.dto.CreateRecruitmentListingRequest.AudienceScopeRequest;
import com.mannschaft.app.recruitment.dto.CreateRecruitmentListingRequest.RecruitmentAudienceScopeType;
import com.mannschaft.app.recruitment.entity.RecruitmentListingAudienceScopeEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentDistributionTargetEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentListingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantHistoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentReminderEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentTemplateEntity;
import com.mannschaft.app.recruitment.event.RecruitmentParticipantConfirmedEvent;
import com.mannschaft.app.recruitment.event.RecruitmentCancelledEvent;
import com.mannschaft.app.recruitment.event.RecruitmentCancelledNotificationEvent;
import com.mannschaft.app.recruitment.event.RecruitmentNotificationEvent;
import com.mannschaft.app.recruitment.repository.RecruitmentCategoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentDistributionTargetRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentListingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantHistoryRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentReminderRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentTemplateRepository;
import com.mannschaft.app.recruitment.util.LikeEscapeUtil;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.social.FollowerType;
import com.mannschaft.app.social.service.FollowService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * F03.11 募集型予約: 募集枠 中核サービス。
 *
 * 設計書参照:
 * - §5.1 募集作成
 * - §5.6 予約ライン衝突 (Phase 1 ではスタブ)
 * - §5.7 編集時の制約
 * - §9.1 募集 CRUD API
 * - §13 認可
 * - §14.1 認可 / §14.2 トランザクション
 *
 * Phase 1 の限定:
 * - distribution_targets / 通知 / リマインダー → Phase 2
 * - 予約ライン衝突チェック → Phase 4 (スタブのみ)
 * - 自動キャンセルバッチ → Phase 3
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RecruitmentListingService {

    private static final int MAX_FOLLOWER_RECIPIENTS = 10_000;

    private final RecruitmentListingRepository listingRepository;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final RecruitmentCategoryRepository categoryRepository;
    private final RecruitmentDistributionTargetRepository distributionTargetRepository;
    private final RecruitmentReminderRepository reminderRepository;
    private final RecruitmentParticipantRepository participantRepository;
    private final RecruitmentParticipantHistoryRepository participantHistoryRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final RoleService roleService;
    private final FollowService followService;
    private final AccessControlService accessControlService;

    /** 募集作成に必要な権限名（V183 で登録。ADMIN 自動付与・DEPUTY_ADMIN 手動付与）。 */
    private static final String MANAGE_RECRUITMENTS_PERMISSION = "MANAGE_RECRUITMENTS";
    private final RecruitmentMapper mapper;
    private final RecruitmentCancellationPolicyService policyService;
    private final RecruitmentTemplateRepository templateRepository;
    // #2497: 募集枠の論理削除に伴う「未解決の異議」自動取下げ（同一 recruitment ドメイン内の委譲）
    private final RecruitmentNoShowService noShowService;
    private final ContentVisibilityChecker visibilityChecker;
    // F22.1 市: 地域整合・フレンド宛先
    private final MarketRegionValidator marketRegionValidator;
    private final MarketFriendTargetService marketFriendTargetService;
    private final MarketResponseEnricher marketResponseEnricher;
    private final com.mannschaft.app.recruitment.repository.RecruitmentFriendTargetRepository friendTargetRepository;
    // F22.1 市 Phase 2 足場C: 札立て地域の team 既定補完（read-only 横断クエリ）
    private final com.mannschaft.app.team.service.TeamService teamService;
    // F22.1 市 Phase 2 D: 複数地域募集（N:N）の中間表
    private final com.mannschaft.app.recruitment.repository.RecruitmentListingRegionRepository listingRegionRepository;
    private final com.mannschaft.app.recruitment.repository.RecruitmentListingAudienceScopeRepository audienceScopeRepository;

    // ===========================================
    // 取得系
    // ===========================================

    /**
     * スコープの募集枠一覧を返す。
     *
     * <p><b>認可は呼び出し側（Controller）の責務</b>（CMP-261124-0159 PR-W9）。閲覧には共通の門
     * {@code ScopeContentAccessGate#checkScopeContentAccess}（従来の {@code checkMembership} に親チーム上限を足したもの）を
     * 通すが、本クラスはコンストラクタ署名が凍結ストア（D-3）の照合キーに載っているため依存を増やせず、
     * 門は {@code TeamRecruitmentListingController} / {@code OrganizationRecruitmentListingController} が呼ぶ。
     * 認可の入力だった {@code userId} 引数は死んだ引数になるため削除した。</p>
     */
    public Page<RecruitmentListingSummaryResponse> listByScope(
            RecruitmentScopeType scopeType, Long scopeId, String status, Pageable pageable) {
        Page<RecruitmentListingEntity> page;
        if (status != null) {
            RecruitmentListingStatus parsed = RecruitmentListingStatus.valueOf(status);
            page = listingRepository.findByScopeTypeAndScopeIdAndStatusOrderByStartAtDesc(
                    scopeType, scopeId, parsed, pageable);
        } else {
            page = listingRepository.findByScopeTypeAndScopeIdOrderByStartAtDesc(
                    scopeType, scopeId, pageable);
        }
        return page.map(mapper::toListingSummaryResponse);
    }

    /**
     * 認可ファサードが閲覧を許可済みの下書き（DRAFT）募集を返す。管理者判定は呼び出し側（ファサード）で
     * 済んでいるので、ここでは行わない（許可経路の認可クエリを是正前と同数に保つ）。
     *
     * <p>認可の後に募集が公開されていた（DRAFT でなくなった）場合は空を返す。呼び出し側は通常の
     * {@link #getListing} へ切り替え、F00 の可視性判定を通す。</p>
     *
     * @param listingId 募集 ID
     * @return 下書きの募集詳細。DRAFT でなければ空
     */
    public java.util.Optional<RecruitmentListingResponse> findAuthorizedDraftListing(Long listingId) {
        RecruitmentListingEntity entity = findOrThrow(listingId);
        if (entity.getStatus() != RecruitmentListingStatus.DRAFT) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(mapper.toListingResponse(entity));
    }

    public RecruitmentListingResponse getListing(Long listingId, Long userId) {
        RecruitmentListingEntity entity = findOrThrow(listingId);
        // PERSONAL の公開後レスポンスは閲覧者別の表示名・PII 抑制・no-store を担う
        // /api/v1/public/market/** に一本化する。汎用詳細 DTO は scopeId / createdBy 等の
        // 内部 ID を含むため、OPEN/FULL の PERSONAL をここから返してはならない。
        // 不在（RECRUITMENT_001）と同じコードに揃える（MARKET_404 だと SCOPE_ONLY 等の個人札の実在が判る）。
        if (entity.getScopeType() == RecruitmentScopeType.PERSONAL
                && entity.getStatus() != RecruitmentListingStatus.DRAFT) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        // DRAFT は作成者・スコープ ADMIN のみ閲覧可（機能側ローカル要件）。
        // F00 共通基盤の DRAFT 規約は「作成者 + SystemAdmin のみ」だが、
        // Recruitment 機能では従来から TEAM/ORG ADMIN にも DRAFT 閲覧を許可しており、
        // ローカル要件として本ガードで先に通過判定する。
        if (entity.getStatus() == RecruitmentListingStatus.DRAFT) {
            boolean isCreator = entity.getCreatedBy().equals(userId);
            if (entity.getScopeType() == RecruitmentScopeType.PERSONAL) {
                if (!isCreator || !entity.getScopeId().equals(userId)) {
                    throw new BusinessException(RecruitmentErrorCode.DRAFT_VIEW_DENIED);
                }
                return mapper.toListingResponse(entity);
            }
            boolean isAdmin = accessControlService.isAdminOrAbove(
                    userId, entity.getScopeId(), entity.getScopeType().name());
            if (!isCreator && !isAdmin) {
                throw new BusinessException(RecruitmentErrorCode.DRAFT_VIEW_DENIED);
            }
            // DRAFT で creator/admin が確認できた場合は F00 ガードをスキップ
            // (F00 側はこの分岐を SystemAdmin と author 以外で deny するため)
            return mapper.toListingResponse(entity);
        }
        // F00 共通可視性ガード: PUBLIC / SCOPE_ONLY / SUPPORTERS_ONLY / CUSTOM_TEMPLATE を
        // ContentVisibilityChecker.assertCanView 経由で判定する (NOT_FOUND → 404, deny → 403)。
        // F00 Phase C 試験的置換 (2026-05-04): Phase 2 留保コードを本格実装に昇格。
        visibilityChecker.assertCanView(ReferenceType.RECRUITMENT_LISTING, listingId, userId);
        return mapper.toListingResponse(entity);
    }

    /**
     * 募集の認可入力（認可ファサードが 403 / 404 を分けるための最小情報）。
     *
     * @param scopeType  募集のスコープ種別
     * @param scopeId    募集のスコープ ID
     * @param createdBy  作成者
     * @param status     状態
     * @param visibility 公開範囲
     */
    public record ListingAccessScope(
            RecruitmentScopeType scopeType, Long scopeId, Long createdBy,
            RecruitmentListingStatus status, RecruitmentVisibility visibility) {

        /** F00 が「誰でも閲覧できる」と判定する公開物（PUBLIC かつ公開中）か。DRAFT・中止系は含めない。 */
        public boolean isPublicObject() {
            return visibility == RecruitmentVisibility.PUBLIC
                    && (status == RecruitmentListingStatus.OPEN
                    || status == RecruitmentListingStatus.FULL
                    || status == RecruitmentListingStatus.CLOSED
                    || status == RecruitmentListingStatus.COMPLETED);
        }
    }

    /**
     * 認可の前に、募集のスコープを素の読み取りで解決する（readOnly。行ロックは取らない）。
     *
     * <p>不在・論理削除済み・モデレーション非表示は {@code LISTING_NOT_FOUND}(404)。認可ファサードが
     * この結果で許可・403・404 を決め、許可された後に tx 本体が対象を読み直す（認可より前にロックしない）。</p>
     *
     * @param listingId 募集 ID
     * @return 募集の認可入力
     */
    public ListingAccessScope resolveListingScope(Long listingId) {
        RecruitmentListingEntity entity = findOrThrow(listingId);
        return new ListingAccessScope(entity.getScopeType(), entity.getScopeId(), entity.getCreatedBy(),
                entity.getStatus(), entity.getVisibility());
    }

    /**
     * 決済承認に結び付いた募集タイトルを返す。
     * 呼出元は先に対象エスクローの正本と払い手本人を認可する。
     */
    public String getTitleForPaymentApproval(Long listingId) {
        return findOrThrow(listingId).getTitle();
    }

    /** Service 内部用: ID で取得 (アプリ側ヘルパー)。 */
    public RecruitmentListingEntity findOrThrow(Long listingId) {
        return listingRepository.findById(listingId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
    }

    // ===========================================
    // 書込系 (§5.1, §5.7, §9.1)
    // ===========================================

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RecruitmentListingResponse create(
            RecruitmentScopeType scopeType, Long scopeId, Long userId,
            CreateRecruitmentListingRequest request) {
        validatePersonalCreate(scopeType, userId, request);
        // 募集の作成権限（CMP-261005-2105 ⑧・マスター裁可 2026-12-17）。仕様（F03.11 §13・F22.1 04_security §1.1）どおり
        // TEAM / ORGANIZATION は「ADMIN、または MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN」だけ。非所属者・他スコープの ADMIN・
        // SYSTEM_ADMIN は 403 COMMON_002。更新・取り下げ等は従来どおり checkListingManagementAccess（今回は変えない）。
        if (scopeType == RecruitmentScopeType.TEAM || scopeType == RecruitmentScopeType.ORGANIZATION) {
            accessControlService.checkAdminOrHasPermissionInScope(
                    userId, scopeId, scopeType.name(), MANAGE_RECRUITMENTS_PERMISSION);
        } else {
            checkListingManagementAccess(scopeType, scopeId, userId, null);
        }

        // §5.1 必須カテゴリ + 存在チェック
        if (request.getCategoryId() == null) {
            throw new BusinessException(RecruitmentErrorCode.CATEGORY_NOT_SPECIFIED);
        }
        if (!categoryRepository.existsById(request.getCategoryId())) {
            throw new BusinessException(RecruitmentErrorCode.CATEGORY_NOT_SPECIFIED);
        }

        // §5.1 CHECK 制約相当の Java 側検証
        validateListingFields(
                request.getStartAt(), request.getEndAt(),
                request.getApplicationDeadline(), request.getAutoCancelAt(),
                request.getCapacity(), request.getMinCapacity(),
                request.getPaymentEnabled(), request.getPrice());

        // F22.1 市 謝礼決済: 受領主体（payeeKind/payeeUserId）の検証・正規化（02_api_design §3）。
        //   payment_enabled=true ⇒ payee_kind 必須（PAYMENT_C011）／payee_kind=USER ⇒ payee_user_id 必須（C012）
        //   ＆札主 scope 所属者に限定（C013・IDOR 防止）／非 USER は payee_user_id を NULL に正規化。
        boolean paymentEnabled = Boolean.TRUE.equals(request.getPaymentEnabled());
        String effectivePayeeKind = paymentEnabled ? request.getPayeeKind() : null;
        Long effectivePayeeUserId = validateAndNormalizePayee(
                scopeType, scopeId, paymentEnabled,
                request.getPayeeKind(), request.getPayeeUserId());

        // §5.6 予約ライン衝突チェック (Phase 4 で本実装、Phase 1 はスタブ)
        if (request.getReservationLineId() != null && checkLineCollision(
                request.getReservationLineId(), request.getStartAt(), request.getEndAt())) {
            throw new BusinessException(RecruitmentErrorCode.LINE_TIME_CONFLICT);
        }

        // F22.1 市 Phase 2 D: 複数地域募集（N:N）。
        //   request.regions 指定があればそれを正規化・検証し、代表（先頭）を旧単一列に同期する。
        //   未指定なら従来どおり単一 prefectureCode/cityCode を 1 件として扱う（後方互換）。
        //   scope=TEAM かつ地域指定が一切なければ team の地域を既定補完（足場C）。
        List<MarketRegionValidator.ResolvedRegion> resolvedRegions =
                resolveCreateRegions(scopeType, scopeId, request);

        // 代表（先頭）を旧単一列へ同期（後方互換読み）。地域なしは両 null。
        MarketRegionValidator.ResolvedRegion representative = resolvedRegions.isEmpty()
                ? new MarketRegionValidator.ResolvedRegion(null, null)
                : resolvedRegions.get(0);

        // F22.1 市: フレンド宛先・配信対象の整合検証（MARKET_002〜005）
        boolean isFriendOnly = request.getVisibility() == RecruitmentVisibility.FRIEND_TEAMS_ONLY;
        marketFriendTargetService.validate(
                scopeType, scopeId, isFriendOnly,
                request.getFriendTargets(), request.getDistributionTargets());

        Long policyId = request.getCancellationPolicyId();
        if (policyId != null) {
            policyService.validateListingPolicyAssignment(policyId, null, scopeType, scopeId);
        }

        RecruitmentListingEntity entity = RecruitmentListingEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .categoryId(request.getCategoryId())
                .subcategoryId(request.getSubcategoryId())
                .title(request.getTitle())
                .description(request.getDescription())
                .participationType(request.getParticipationType())
                .startAt(request.getStartAt())
                .endAt(request.getEndAt())
                .applicationDeadline(request.getApplicationDeadline())
                .autoCancelAt(request.getAutoCancelAt())
                .capacity(request.getCapacity())
                .minCapacity(request.getMinCapacity())
                .paymentEnabled(paymentEnabled)
                .price(request.getPrice())
                .payeeKind(effectivePayeeKind)
                .payeeUserId(effectivePayeeUserId)
                .visibility(request.getVisibility())
                // PERSONAL は将来の呼出側変更でも Phase 2 の DRAFT 不変条件を失わない。
                .status(RecruitmentListingStatus.DRAFT)
                .location(request.getLocation())
                .prefectureCode(representative.prefectureCode())
                .cityCode(representative.cityCode())
                .reservationLineId(request.getReservationLineId())
                .imageUrl(request.getImageUrl())
                .cancellationPolicyId(policyId)
                .createdBy(userId)
                .build();

        RecruitmentListingEntity saved = listingRepository.save(entity);

        // F22.1 市: フレンド宛先を保存（検証済み）
        marketFriendTargetService.replaceTargets(
                saved.getId(), isFriendOnly, request.getFriendTargets());

        // F22.1 市 Phase 2 D: 複数地域（N:N）を中間表へ replace（検証済み・代表は旧単一列に同期済み）。
        replaceListingRegions(saved.getId(), resolvedRegions);
        if (scopeType == RecruitmentScopeType.PERSONAL) {
            replaceAudienceScopes(saved.getId(), request.getAudienceScopes());
        }

        log.info("F03.11 募集枠作成: id={}, scope={}/{}, status=DRAFT, regions={}",
                saved.getId(), scopeType, scopeId, resolvedRegions.size());
        return marketResponseEnricher.enrich(mapper.toListingResponse(saved), saved);
    }

    /**
     * §5.1.2 テンプレートから募集枠を作成する。
     * テンプレートの default_* フィールドをベースに、リクエストの値で上書きする。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RecruitmentListingResponse createFromTemplate(
            RecruitmentScopeType scopeType, Long scopeId, Long userId,
            CreateFromTemplateRequest request) {
        Long templateId = request.getTemplateId();
        // 作成権限は create と同じ（MANAGE_RECRUITMENTS。CMP-261005-2105 ⑧）
        if (scopeType == RecruitmentScopeType.TEAM || scopeType == RecruitmentScopeType.ORGANIZATION) {
            accessControlService.checkAdminOrHasPermissionInScope(
                    userId, scopeId, scopeType.name(), MANAGE_RECRUITMENTS_PERMISSION);
        } else {
            accessControlService.checkAdminOrAbove(userId, scopeId, scopeType.name());
        }

        // スコープ外のテンプレートも未登録と同じ 404 にする（CMP-260923-0954 W5 C3）。
        RecruitmentTemplateEntity template = templateRepository.findActiveByScopeForUpdate(templateId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.TEMPLATE_NOT_FOUND));
        String location = template.getDefaultLocation();
        if (location == null || location.isBlank()) {
            throw new BusinessException(CommonErrorCode.COMMON_001, List.of(
                    new ErrorResponse.FieldError(
                            "location", "location must not be blank")));
        }

        Long policyId = policyService.snapshotTemplatePolicy(
                template.getDefaultCancellationPolicyId(), scopeType, scopeId, userId);

        // テンプレートのデフォルト値とリクエストの値をマージ
        LocalDateTime startAt = request.getStartAt();
        // endAt: 指定がなければ startAt + durationMinutes
        LocalDateTime endAt = request.getEndAt() != null
                ? request.getEndAt()
                : startAt.plusMinutes(template.getDefaultDurationMinutes());
        LocalDateTime deadline = request.getApplicationDeadline() != null
                ? request.getApplicationDeadline()
                : startAt.minusHours(template.getDefaultApplicationDeadlineHours());
        LocalDateTime autoCancelAt = request.getAutoCancelAt() != null
                ? request.getAutoCancelAt()
                : deadline.minusHours(template.getDefaultAutoCancelHours());

        CreateRecruitmentListingRequest createReq = new CreateRecruitmentListingRequest(
                template.getCategoryId(),
                template.getSubcategoryId(),
                template.getTitle(),
                template.getDescription(),
                template.getParticipationType(),
                startAt,
                endAt,
                deadline,
                autoCancelAt,
                request.getCapacity() != null ? request.getCapacity() : template.getDefaultCapacity(),
                request.getMinCapacity() != null ? request.getMinCapacity() : template.getDefaultMinCapacity(),
                // F22.1 市 謝礼決済: テンプレートには受領主体（payee）の既定列が無いため、テンプレート経由作成では
                // 謝礼決済を無効固定にする（保守的既定）。template.default_payment_enabled=true でも payee 未指定では
                // CHECK（chk_rl_payee）を満たせないため、payment_enabled=true で起票せず DRAFT は決済無効で作る。
                // 謝礼決済を有効にしたい札は通常の create/update で payeeKind を指定して設定する。
                false,
                template.getDefaultPrice(),
                template.getDefaultVisibility(),
                location,
                template.getDefaultReservationLineId(),
                template.getDefaultImageUrl(),
                policyId,
                // F22.1 市: テンプレート経由作成では地域・フレンド宛先・配信対象は未指定
                null,   // prefectureCode
                null,   // cityCode
                null,   // friendTargets
                null,   // distributionTargets
                null,   // regions（複数地域・Phase2 D）
                // F22.1 市 謝礼決済: テンプレートに payee 既定列が無いため受領主体は未指定（payee null）。
                // テンプレート default_payment_enabled=true が来ても、payeeKind 未指定では検証で弾かれるため、
                // create() 側で payment_enabled を payeeKind 整合に倒さず素直に検証へ通す（CHECK 違反を起こさない）。
                null,   // payeeKind
                null    // payeeUserId
        );

        RecruitmentListingResponse response = create(scopeType, scopeId, userId, createReq);
        findOrThrow(response.getId()).assignTemplate(templateId);

        // 通常作成画面と同じ配信先を、PUBLIC を選択したテンプレートだけに設定する。
        if (template.getDefaultVisibility() == RecruitmentVisibility.PUBLIC) {
            replaceDistributionTargets(response.getId(), List.of(RecruitmentDistributionTargetType.PUBLIC_FEED));
        }

        log.info("F03.11 テンプレートから募集枠作成: templateId={}, listingId={}", templateId, response.getId());
        return response;
    }

    /**
     * 募集を編集する（<b>tx 本体</b>）。
     *
     * <p>認可は {@link RecruitmentListingFacade#update} が tx の外で済ませる。本メソッドは認可の後に募集を
     * FOR UPDATE で読み直し（論理削除済みなら {@code LISTING_NOT_FOUND}(404)・DB 不変）、状態の判定もここで行う。
     * 募集のスコープ列は不変という前提。</p>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RecruitmentListingResponse update(Long listingId, Long userId, UpdateRecruitmentListingRequest request) {
        request.getMutationScope().lock(scopeLifecycleLockService, RecruitmentErrorCode.LISTING_NOT_FOUND);
        return updateInternal(listingId, userId, request, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RecruitmentListingResponse updatePersonalDraft(Long listingId, Long userId,
            UpdateRecruitmentListingRequest request) {
        // 個人札の本人判定は updateInternal の外（本メソッド）で行う。updateInternal は認可を持たない tx 本体のため。
        RecruitmentListingEntity owned = listingRepository.findByIdAndScopeTypeAndScopeIdForUpdate(
                        listingId, RecruitmentScopeType.PERSONAL, userId)
                .orElseThrow(() -> new BusinessException(
                        com.mannschaft.app.market.MarketErrorCode.LISTING_NOT_FOUND));
        checkListingManagementAccess(owned.getScopeType(), owned.getScopeId(), userId, owned.getCreatedBy());
        return updateInternal(listingId, userId, request, true);
    }

    private RecruitmentListingResponse updateInternal(Long listingId, Long userId,
            UpdateRecruitmentListingRequest request, boolean personalRoute) {
        // §5.7 編集時の制約 — PESSIMISTIC_WRITE で行ロック取得（認可の後にだけ取る）
        RecruitmentListingEntity entity = personalRoute
                ? listingRepository.findByIdAndScopeTypeAndScopeIdForUpdate(
                        listingId, RecruitmentScopeType.PERSONAL, userId)
                        .orElseThrow(() -> new BusinessException(
                                com.mannschaft.app.market.MarketErrorCode.LISTING_NOT_FOUND))
                : findAuthorizedWriteTarget(listingId, request.getMutationScope());
        if (!personalRoute && entity.getScopeType() == RecruitmentScopeType.PERSONAL) {
            // 汎用編集 EP は個人札を扱わない。不在と同じコードで隠す（認可ファサードが先に弾くため通常は到達しない）。
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        validatePersonalUpdate(entity, userId, request);
        if (personalRoute && entity.getStatus() != RecruitmentListingStatus.DRAFT) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
        }

        // Service 層でも事前検証 (Entity 内に防御的二重検証あり)
        if (entity.getStatus() == RecruitmentListingStatus.COMPLETED) {
            throw new BusinessException(RecruitmentErrorCode.COMPLETED_NOT_EDITABLE);
        }
        if (request.getCapacity() != null && request.getCapacity() < entity.getConfirmedCount()) {
            throw new BusinessException(RecruitmentErrorCode.CAPACITY_BELOW_CONFIRMED);
        }

        // F22.1 市 謝礼決済: 受領主体の編集検証（PATCH・02_api_design §3）。
        //   effective 値（リクエスト未指定なら現状維持）で検証する。payee_kind=USER の受領者は札主 scope 所属者に
        //   限定（C013・IDOR 防止）。entity.updateForEdit も防御的に再検証するが、所属検証（repository 要）は Service。
        boolean effectivePaymentEnabled = request.getPaymentEnabled() != null
                ? request.getPaymentEnabled() : entity.getPaymentEnabled();
        String effectivePayeeKind = request.getPayeeKind() != null
                ? request.getPayeeKind() : entity.getPayeeKind();
        Long effectivePayeeUserId = request.getPayeeUserId() != null
                ? request.getPayeeUserId() : entity.getPayeeUserId();
        validateAndNormalizePayee(
                entity.getScopeType(), entity.getScopeId(),
                Boolean.TRUE.equals(effectivePaymentEnabled),
                effectivePayeeKind, effectivePayeeUserId);

        Long policyId = request.getCancellationPolicyId();
        if (policyId != null) {
            policyService.validateListingPolicyAssignment(policyId, entity.getCancellationPolicyId(),
                    entity.getScopeType(), entity.getScopeId());
        }
        try {
            entity.updateForEdit(
                    request.getTitle(),
                    request.getDescription(),
                    request.getSubcategoryId(),
                    request.getStartAt(),
                    request.getEndAt(),
                    request.getApplicationDeadline(),
                    request.getAutoCancelAt(),
                    request.getCapacity(),
                    request.getMinCapacity(),
                    request.getPaymentEnabled(),
                    request.getPrice(),
                    request.getVisibility(),
                    request.getLocation(),
                    request.getReservationLineId(),
                    request.getImageUrl(),
                    policyId,
                    request.getPayeeKind(),
                    request.getPayeeUserId()
            );
        } catch (IllegalStateException e) {
            log.warn("F03.11 募集枠編集失敗: id={}, reason={}", listingId, e.getMessage());
            throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
        }

        // F22.1 市 Phase 2 D: 地域コードの変更（§6.5・複数地域 N:N 対応）。
        //   regions 指定（非 null）→ 中間表を全置換し代表を旧単一列に同期。空配列はクリア。
        //   regions 未指定（null）で単一フィールドのいずれか指定 → 後方互換で 1 件として置換。
        //   いずれも未指定 → 地域変更なし。
        List<MarketRegionValidator.ResolvedRegion> updatedRegions = resolveUpdateRegions(request);
        if (updatedRegions != null) {
            MarketRegionValidator.ResolvedRegion representative = updatedRegions.isEmpty()
                    ? new MarketRegionValidator.ResolvedRegion(null, null)
                    : updatedRegions.get(0);
            entity.updateRegion(representative.prefectureCode(), representative.cityCode());
            replaceListingRegions(listingId, updatedRegions);
        }

        if (entity.getScopeType() == RecruitmentScopeType.PERSONAL) {
            replacePersonalAudienceScopesIfNeeded(entity, request);
        }

        RecruitmentListingEntity saved = listingRepository.save(entity);
        log.info("F03.11 募集枠編集: id={}", listingId);
        return marketResponseEnricher.enrich(mapper.toListingResponse(saved), saved);
    }

    /**
     * 募集を公開する（DRAFT → OPEN。<b>tx 本体</b>）。
     *
     * <p>認可は {@link RecruitmentListingFacade#publish} が tx の外で済ませる。本メソッドは認可の後に募集を
     * FOR UPDATE で読み直し（論理削除済みなら 404・DB 不変）、状態・公開範囲の判定もここで行う。</p>
     */
    @Transactional
    public RecruitmentListingResponse publish(Long listingId, Long userId) {
        RecruitmentMutationScope mutation = RecruitmentListingAuthorizedMutation.requirePublish(listingId, userId);
        mutation.lock(scopeLifecycleLockService, RecruitmentErrorCode.LISTING_NOT_FOUND);
        RecruitmentListingEntity entity = findAuthorizedWriteTarget(listingId, mutation);
        RecruitmentOperationalScopeGuard.requireVisibilityConfigurable(entity);

        // F22.1 市: FRIEND_TEAMS_ONLY は distribution_targets を使わず、フレンド宛先で配信する（§3 / §7）。
        boolean isFriendOnly = entity.getVisibility() == RecruitmentVisibility.FRIEND_TEAMS_ONLY;
        if (isFriendOnly) {
            // 宛先0件は MARKET_002（OPEN 遷移を許さない）。
            if (friendTargetRepository.countByListingId(listingId) == 0) {
                throw new BusinessException(
                        com.mannschaft.app.market.MarketErrorCode.FRIEND_TARGETS_REQUIRED);
            }
            try {
                entity.publish();
            } catch (IllegalStateException e) {
                throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
            }
            RecruitmentListingEntity saved = listingRepository.save(entity);
            // フレンドチーム管理者へ「届いた札」配信（§7）。Issue #2997: 業務TXは受信者を確定して
            // publishEvent するのみ。通知の作成・配送は AFTER_COMMIT の RecruitmentNotificationListener が行う。
            // （フレンド宛は TEAM スコープの札のみ成立する）
            if (saved.getScopeType() == RecruitmentScopeType.TEAM) {
                Set<Long> friendRecipients = marketFriendTargetService
                        .resolveFriendListingRecipientUserIds(saved.getScopeId(), saved.getId());
                if (!friendRecipients.isEmpty()) {
                    eventPublisher.publishEvent(RecruitmentNotificationEvent.friendListing(
                            saved.getId(), new ArrayList<>(friendRecipients)));
                }
            }
            log.info("F22.1 市: フレンド宛非公開札を公開: id={} → OPEN", listingId);
            return marketResponseEnricher.enrich(mapper.toListingResponse(saved), saved);
        }

        // Phase 2: §5.1 ステップ4 配信対象0件チェック (RECRUITMENT_204)
        int targetCount = distributionTargetRepository.countByListingId(listingId);
        if (targetCount == 0) {
            throw new BusinessException(RecruitmentErrorCode.EMPTY_DISTRIBUTION_TARGETS);
        }

        // Phase 2: §5.1 visibility と distribution_targets の整合性チェック (RECRUITMENT_207)
        List<RecruitmentDistributionTargetEntity> targets = distributionTargetRepository.findByListingId(listingId);
        validateVisibilityAndTargets(entity.getVisibility(), targets);

        try {
            entity.publish();
        } catch (IllegalStateException e) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
        }

        RecruitmentListingEntity saved = listingRepository.save(entity);

        // Phase 2: RECRUITMENT_PUBLISHED 通知。Issue #2997: 業務TXは受信者を確定して publishEvent するのみ。
        // 通知の作成・配送は AFTER_COMMIT の RecruitmentNotificationListener が行う。
        List<Long> publishedRecipients = resolvePublishedRecipients(saved, targets);
        if (!publishedRecipients.isEmpty()) {
            eventPublisher.publishEvent(
                    RecruitmentNotificationEvent.published(saved.getId(), publishedRecipients));
        }
        log.info("F03.11 RECRUITMENT_PUBLISHED 通知対象: listingId={}, targetUsers={}",
                saved.getId(), publishedRecipients.size());

        log.info("F03.11 募集枠公開: id={} → OPEN, targets={}", listingId, targetCount);
        return marketResponseEnricher.enrich(mapper.toListingResponse(saved), saved);
    }

    /** 個人札だけの公開。汎用 publish は PERSONAL を引き続き拒否する。 */
    @Transactional
    public RecruitmentListingResponse publishPersonal(Long listingId, Long userId) {
        RecruitmentListingEntity entity = listingRepository
                .findByIdAndScopeTypeAndScopeIdForUpdate(listingId, RecruitmentScopeType.PERSONAL, userId)
                .orElseThrow(() -> new BusinessException(MarketErrorCode.LISTING_NOT_FOUND));
        checkListingManagementAccess(entity.getScopeType(), entity.getScopeId(), userId, entity.getCreatedBy());
        if (entity.getCreatedBy() == null || !entity.getCreatedBy().equals(userId)) {
            throw new BusinessException(MarketErrorCode.LISTING_NOT_FOUND);
        }
        validatePersonalPaymentState(entity);
        if (entity.getVisibility() != RecruitmentVisibility.PUBLIC
                && entity.getVisibility() != RecruitmentVisibility.SELECTED_SCOPES) {
            throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
        }
        if (entity.getVisibility() == RecruitmentVisibility.SELECTED_SCOPES
                && audienceScopeRepository.countByListingId(entity.getId()) == 0) {
            throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
        }
        try {
            entity.publish();
        } catch (IllegalStateException e) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
        }
        RecruitmentListingEntity saved = listingRepository.save(entity);
        // 個人札の公開は個別通知・配信対象を持たない。
        return marketResponseEnricher.enrich(mapper.toListingResponse(saved), saved);
    }

    /**
     * 申込確定の認可入力（募集のスコープ）。
     *
     * @param scopeType 募集のスコープ種別（TEAM / ORGANIZATION のみ）
     * @param scopeId   募集のスコープ ID
     */
    public record ConfirmScope(RecruitmentScopeType scopeType, Long scopeId) {
    }

    /**
     * 申込確定の認可の前に、参加者→募集をたどってスコープを解決する（readOnly・素の読み取り。行ロックは取らない）。
     *
     * <p>参加者不在・パスの listingId と参加者の募集の不一致・募集不在（論理削除・モデレーション非表示）・
     * 募集が TEAM/ORGANIZATION でない（PERSONAL・GLOBAL）は、すべて同じ {@code LISTING_NOT_FOUND}(404)。
     * 是正前は PERSONAL・GLOBAL だけ {@code MARKET_404} で、コードが割れていた。</p>
     *
     * <p>モデレーション非表示の募集は是正前から不在扱いだった（行ロック取得が {@code RecruitmentListingEntity} の
     * {@code @SQLRestriction} に掛かるため）。その挙動を維持する。</p>
     *
     * @param listingId     パスの募集 ID
     * @param participantId 参加者 ID
     * @return 募集のスコープ
     */
    public ConfirmScope resolveConfirmScope(Long listingId, Long participantId) {
        RecruitmentParticipantEntity participant = participantRepository.findById(participantId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
        if (!participant.getListingId().equals(listingId)) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        RecruitmentListingEntity listing = listingRepository.findById(participant.getListingId())
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
        requireConfirmableScope(listing);
        return new ConfirmScope(listing.getScopeType(), listing.getScopeId());
    }

    private static void requireConfirmableScope(RecruitmentListingEntity listing) {
        if (listing.getScopeType() != RecruitmentScopeType.TEAM
                && listing.getScopeType() != RecruitmentScopeType.ORGANIZATION) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
    }

    /**
     * Phase 2: 管理者による申込確定 + リマインダー作成 + RECRUITMENT_CONFIRMED 通知（<b>tx 本体</b>）。
     *
     * <p>認可は {@link RecruitmentMoneyFacade#confirmApplication} が tx の外で済ませる。本メソッドは認可の後に
     * 参加者→募集をたどり直し（どれかが不在なら {@code LISTING_NOT_FOUND}(404)・DB 不変）、
     * 行ロック（FOR UPDATE）は参加者→募集の順にここで初めて取る（認可より前にロックしない）。
     * 状態判定（APPLIED 以外は 409）は認可の後。募集のスコープ列は不変という前提。</p>
     *
     * @param participantId 参加者ID
     * @param adminId       実行管理者ID
     * @return 更新された参加者レスポンス
     */
    @Transactional
    public RecruitmentParticipantResponse confirmApplication(Long listingId, Long participantId, Long adminId,
            RecruitmentMutationScope mutation) {
        mutation.lock(scopeLifecycleLockService, RecruitmentErrorCode.LISTING_NOT_FOUND);
        RecruitmentParticipantEntity participant = participantRepository.findByIdForUpdate(participantId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));

        if (!Objects.equals(listingId, participant.getListingId())) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        RecruitmentListingEntity listing = findAuthorizedWriteTarget(listingId, mutation);
        requireConfirmableScope(listing);

        if (participant.getStatus() != RecruitmentParticipantStatus.APPLIED) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
        }

        participant.confirm();
        participantRepository.save(participant);

        // 履歴記録
        participantHistoryRepository.save(RecruitmentParticipantHistoryEntity.builder()
                .participantId(participant.getId())
                .listingId(participant.getListingId())
                .oldStatus(RecruitmentParticipantStatus.APPLIED)
                .newStatus(RecruitmentParticipantStatus.CONFIRMED)
                .changedBy(adminId)
                .changeReason(com.mannschaft.app.recruitment.ParticipantHistoryReason.ADMIN_ACTION)
                .build());

        // listing の confirmed_count をインクリメント
        listingRepository.incrementConfirmedAtomic(participant.getListingId());

        // 旧来の管理者確定経路でも、応募者本人が決済確認を再開できるよう謝礼の与信を起票する。
        if (Boolean.TRUE.equals(listing.getPaymentEnabled())
                && listing.getPrice() != null
                && participant.getUserId() != null) {
            eventPublisher.publishEvent(new RecruitmentParticipantConfirmedEvent(
                    listing.getId(),
                    participant.getId(),
                    participant.getUserId(),
                    listing.getScopeType().name(),
                    listing.getScopeId(),
                    listing.getPayeeKind(),
                    listing.getPayeeUserId(),
                    listing.getPrice().longValue(),
                    listing.getStartAt()));
        }

        // リマインダー作成 (start_at - 24h UTC)
        LocalDateTime remindAt = listing.getStartAt().minusHours(24);
        if (remindAt.isAfter(LocalDateTime.now())) {
            reminderRepository.save(RecruitmentReminderEntity.builder()
                    .listingId(listing.getId())
                    .participantId(participant.getId())
                    .remindAt(remindAt)
                    .build());
        }

        // RECRUITMENT_CONFIRMED 通知。Issue #2997: 業務TXは publishEvent のみ。
        // 文面組み立て・配送は AFTER_COMMIT の RecruitmentNotificationListener が行う。
        if (participant.getUserId() != null) {
            eventPublisher.publishEvent(RecruitmentNotificationEvent.confirmed(
                    listing.getId(), participant.getUserId(), adminId));
        }

        log.info("F03.11 申込確定: participantId={}, listingId={}", participantId, listing.getId());
        return mapper.toParticipantResponse(participant);
    }

    /**
     * Phase 2: 自分の参加予定一覧 (CONFIRMED/WAITLISTED/APPLIED)。
     *
     * @param userId ユーザーID
     * @return 参加予定レスポンスリスト
     */
    public List<RecruitmentParticipantResponse> getMyListings(Long userId) {
        return mapper.toParticipantResponseList(
                participantRepository.findMyActiveParticipations(userId));
    }

    /**
     * Phase 2: フォロー先・サポーター先スコープの最新 OPEN 募集20件。
     *
     * @param userId ユーザーID
     * @return フィードアイテムレスポンスリスト (最大20件)
     */
    public List<RecruitmentFeedItemResponse> getMyFeed(Long userId) {
        // フォロー先チーム・組織の scopeId を収集
        List<Long> followedTeamIds = followService.listFollowedIds(userId, FollowerType.TEAM);
        List<Long> followedOrgIds = followService.listFollowedIds(userId, FollowerType.ORGANIZATION);

        // サポーター所属スコープの scopeId を収集 (user_roles から直接取得)
        Set<Long> allScopeIds = new java.util.LinkedHashSet<>();
        allScopeIds.addAll(followedTeamIds);
        allScopeIds.addAll(followedOrgIds);

        // 自身の所属チーム・組織IDも追加（CMP-027: user_roles ∪ memberships の在籍。SUPPORTER 含む）
        allScopeIds.addAll(membershipScopeQueryService.findActiveTeamIds(userId));
        allScopeIds.addAll(membershipScopeQueryService.findActiveOrganizationIds(userId));

        if (allScopeIds.isEmpty()) {
            return List.of();
        }

        List<RecruitmentListingEntity> listings = listingRepository.findOpenByScopeIds(
                new ArrayList<>(allScopeIds), PageRequest.of(0, 20));
        return mapper.toFeedItemResponseList(listings);
    }

    /**
     * 募集を主催者として中止する（<b>tx 本体</b>）。
     *
     * <p>認可は {@link RecruitmentListingFacade#cancel} が tx の外で済ませる。本メソッドは認可の後に募集を
     * FOR UPDATE で読み直し（論理削除済みなら 404・DB 不変）、状態の判定（中止済みは 409）もここで行う。</p>
     */
    @Transactional
    public RecruitmentListingResponse cancelByAdmin(Long listingId, Long userId, CancelRecruitmentListingRequest request,
            RecruitmentMutationScope mutation) {
        mutation.lock(scopeLifecycleLockService, RecruitmentErrorCode.LISTING_NOT_FOUND);
        RecruitmentListingEntity entity = findAuthorizedWriteTarget(listingId, mutation);
        return cancelInternal(listingId, entity, userId, request, false);
    }

    @Transactional
    public RecruitmentListingResponse cancelPersonalListing(Long listingId, Long userId,
            CancelRecruitmentListingRequest request) {
        // 個人札の本人判定は cancelInternal の外（本メソッド）で行う。cancelInternal は認可を持たない tx 本体のため。
        RecruitmentListingEntity owned = listingRepository.findByIdAndScopeTypeAndScopeIdForUpdate(
                        listingId, RecruitmentScopeType.PERSONAL, userId)
                .orElseThrow(() -> new BusinessException(
                        com.mannschaft.app.market.MarketErrorCode.LISTING_NOT_FOUND));
        checkListingManagementAccess(owned.getScopeType(), owned.getScopeId(), userId, owned.getCreatedBy());
        return cancelInternal(listingId, owned, userId, request, true);
    }

    private RecruitmentListingResponse cancelInternal(Long listingId, RecruitmentListingEntity entity, Long userId,
            CancelRecruitmentListingRequest request, boolean personalRoute) {
        if (!personalRoute) {
            // 汎用の中止 EP は個人札を扱わない。不在と同じコードで隠す（認可ファサードが先に弾くため通常は到達しない）。
            RecruitmentOperationalScopeGuard.requireTeamOrOrganizationOrNotFound(entity);
        }
        try {
            entity.cancelByAdmin(userId, request != null ? request.getReason() : null);
        } catch (IllegalStateException e) {
            throw new BusinessException(RecruitmentErrorCode.ALREADY_CANCELLED);
        }

        RecruitmentListingEntity saved = listingRepository.save(entity);
        Set<Long> affectedUserIds = cancelActiveParticipants(listingId, userId);
        // Issue #2990 L2: 取下げ通知は業務TX内で発火せず AFTER_COMMIT 後の配送リスナーへ移す（原則5）。
        // 是正前はここで notifyAllLocalized（非バルク = REQUIRED 伝播）を同期実行しており、
        // 通知の DB 例外が rollback-only を残して募集キャンセルごと巻き戻していた。
        eventPublisher.publishEvent(new RecruitmentCancelledNotificationEvent(
                saved.getId(), List.copyOf(affectedUserIds)));
        eventPublisher.publishEvent(new RecruitmentCancelledEvent(
                saved.getId(), Boolean.TRUE.equals(saved.getPaymentEnabled())));
        log.info("F03.11 募集枠キャンセル(主催者): id={}", listingId);
        return mapper.toListingResponse(saved);
    }

    private Set<Long> cancelActiveParticipants(Long listingId, Long actorUserId) {
        Set<Long> affectedUserIds = new LinkedHashSet<>();
        List<RecruitmentParticipantStatus> activeStatuses = List.of(
                RecruitmentParticipantStatus.APPLIED,
                RecruitmentParticipantStatus.CONFIRMED,
                RecruitmentParticipantStatus.WAITLISTED);
        while (true) {
            Page<RecruitmentParticipantEntity> page = participantRepository.findByListingIdAndStatusIn(
                    listingId, activeStatuses, PageRequest.of(0, 100));
            if (page.isEmpty()) {
                break;
            }
            for (RecruitmentParticipantEntity participant : page.getContent()) {
                RecruitmentParticipantStatus oldStatus = participant.getStatus();
                participant.cancelByAdmin(actorUserId);
                participantRepository.save(participant);
                participantHistoryRepository.save(RecruitmentParticipantHistoryEntity.builder()
                        .participantId(participant.getId())
                        .listingId(listingId)
                        .oldStatus(oldStatus)
                        .newStatus(RecruitmentParticipantStatus.CANCELLED)
                        .changedBy(actorUserId)
                        .changeReason(com.mannschaft.app.recruitment.ParticipantHistoryReason.ADMIN_ACTION)
                        .build());
                Long recipientUserId = participant.getUserId() != null
                        ? participant.getUserId() : participant.getAppliedBy();
                if (recipientUserId != null) {
                    affectedUserIds.add(recipientUserId);
                }
            }
        }
        return affectedUserIds;
    }

    /**
     * 募集枠を論理削除する。
     *
     * <p><b>#2497: 配下の未解決異議を巻き取る。</b> 募集枠を論理削除すると、NO_SHOW 記録の
     * スコープ帰属を得るための JOIN 先（{@code RecruitmentListingEntity}）が
     * {@code @SQLRestriction("deleted_at IS NULL")} で引けなくなり、
     * <b>異議解決 EP が二度と通らなくなる</b>。一方 {@code countConfirmedNoShows} は
     * 「{@code REVOKED} 以外は算入」のため、未解決の異議はペナルティに算入され続ける。
     * 放置すると利用者は「異議を申し立てたのに永久に裁かれず、ペナルティだけ負う」状態になるため、
     * 論理削除と同一トランザクションで未解決の異議を {@code REVOKED}（認容）として取り下げる。
     * 詳細な根拠は {@link RecruitmentNoShowService#autoRevokeOpenDisputesOnListingArchived} を参照。</p>
     *
     * <p>本メソッドは <b>tx 本体</b>。認可は {@link RecruitmentListingFacade#archive} が tx の外で済ませる。
     * 認可の後に募集を FOR UPDATE で読み直し（論理削除済みなら 404・DB 不変）、異議の取下げもここで行う。</p>
     *
     * @param listingId 募集枠 ID
     * @param userId    実行ユーザー ID（スコープ管理者以上。認可済み）
     */
    @Transactional
    public void archive(Long listingId, Long userId) {
        RecruitmentMutationScope mutation = RecruitmentListingAuthorizedMutation.requireArchive(listingId, userId);
        mutation.lock(scopeLifecycleLockService, RecruitmentErrorCode.LISTING_NOT_FOUND);
        RecruitmentListingEntity entity = findAuthorizedWriteTarget(listingId, mutation);
        RecruitmentOperationalScopeGuard.requireTeamOrOrganizationOrNotFound(entity);

        entity.softDelete();
        listingRepository.save(entity);

        // #2497: 裁定の根拠（募集枠）が消える前に、未解決の異議をまとめて取り下げる。
        // 同一 recruitment ドメイン内の委譲であり、トランザクションはドメインを越えない。
        int autoRevoked = noShowService.autoRevokeOpenDisputesOnListingArchived(
                listingId, entity.getScopeType(), entity.getScopeId(), userId);

        log.info("F03.11 募集枠論理削除: id={}, 異議自動取下げ={}件", listingId, autoRevoked);
    }

    // ===========================================
    // Phase 2: 配信対象設定 (§9.3)
    // ===========================================

    /**
     * 募集の配信対象を設定する。残す配信対象は同じ行を維持する。
     *
     * <p><b>tx 本体</b>。認可は {@link RecruitmentListingFacade#setDistributionTargets} が tx の外で済ませる。
     * 認可の後に募集を行ロック付きで読み直し（論理削除済みなら 404・DB 不変）、公開処理と直列化する。</p>
     *
     * @param listingId   募集ID
     * @param targetTypes 配信対象種別リスト
     * @return 設定後の配信対象レスポンスリスト
     */
    @Transactional
    public List<com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse> setDistributionTargets(
            Long listingId,
            List<RecruitmentDistributionTargetType> targetTypes, RecruitmentMutationScope mutation) {
        mutation.lock(scopeLifecycleLockService, RecruitmentErrorCode.LISTING_NOT_FOUND);
        RecruitmentListingEntity entity = findAuthorizedWriteTarget(listingId, mutation);
        RecruitmentOperationalScopeGuard.requireVisibilityConfigurable(entity);
        return replaceDistributionTargets(listingId, targetTypes);
    }

    private RecruitmentListingEntity findAuthorizedWriteTarget(Long listingId, RecruitmentMutationScope mutation) {
        RecruitmentListingEntity entity = listingRepository.findByIdForUpdate(listingId)
                .orElseThrow(() -> new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND));
        mutation.checkTarget(entity.getScopeType(), entity.getScopeId(), RecruitmentErrorCode.LISTING_NOT_FOUND);
        return entity;
    }

    private List<com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse> replaceDistributionTargets(
            Long listingId, List<RecruitmentDistributionTargetType> targetTypes) {
        Set<RecruitmentDistributionTargetType> desired = new LinkedHashSet<>(targetTypes);
        Map<RecruitmentDistributionTargetType, RecruitmentDistributionTargetEntity> retained =
                new EnumMap<>(RecruitmentDistributionTargetType.class);
        for (RecruitmentDistributionTargetEntity target : distributionTargetRepository.findByListingId(listingId)) {
            if (desired.contains(target.getTargetType())) {
                retained.put(target.getTargetType(), target);
            } else {
                distributionTargetRepository.delete(target);
            }
        }

        log.info("F03.11 配信対象設定: listingId={}, types={}", listingId, desired);
        return desired.stream()
                .map(type -> retained.computeIfAbsent(type, key -> distributionTargetRepository.save(
                        RecruitmentDistributionTargetEntity.builder()
                                .listingId(listingId)
                                .targetType(key)
                                .build())))
                .map(t -> new com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse(
                        t.getId(), t.getListingId(), t.getTargetType().name(), t.getCreatedAt()))
                .toList();
    }

    /**
     * 募集の配信対象を取得する（<b>tx 本体</b>）。
     *
     * <p>認可は {@link RecruitmentListingFacade#getDistributionTargets} が tx の外で済ませる。
     * 認可の後に募集を読み直し（論理削除済みなら 404）、公開範囲の判定もここで行う。</p>
     */
    public List<com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse> getDistributionTargets(
            Long listingId) {
        RecruitmentListingEntity entity = findOrThrow(listingId);
        RecruitmentOperationalScopeGuard.requireVisibilityConfigurable(entity);
        return distributionTargetRepository.findByListingId(listingId).stream()
                .map(t -> new com.mannschaft.app.recruitment.dto.RecruitmentDistributionTargetResponse(
                        t.getId(), t.getListingId(), t.getTargetType().name(), t.getCreatedAt()))
                .collect(Collectors.toList());
    }

    // ===========================================
    // Phase 2 プライベートヘルパー
    // ===========================================

    /**
     * visibility と distribution_targets の整合性を検証する (RECRUITMENT_207)。
     * - PUBLIC → PUBLIC_FEED が含まれていること
     * - SUPPORTERS_ONLY → SUPPORTERS が含まれていること
     */
    private void validateVisibilityAndTargets(
            RecruitmentVisibility visibility,
            List<RecruitmentDistributionTargetEntity> targets) {
        // CUSTOM_TEMPLATE は distribution_targets の制約なし（テンプレートが判定を担う）
        if (visibility == RecruitmentVisibility.CUSTOM_TEMPLATE) {
            return;
        }

        Set<RecruitmentDistributionTargetType> typeSet = targets.stream()
                .map(RecruitmentDistributionTargetEntity::getTargetType)
                .collect(Collectors.toSet());

        if (visibility == RecruitmentVisibility.PUBLIC
                && !typeSet.contains(RecruitmentDistributionTargetType.PUBLIC_FEED)) {
            throw new BusinessException(RecruitmentErrorCode.VISIBILITY_TARGETS_INCONSISTENT);
        }
        if (visibility == RecruitmentVisibility.SUPPORTERS_ONLY
                && !typeSet.contains(RecruitmentDistributionTargetType.SUPPORTERS)) {
            throw new BusinessException(RecruitmentErrorCode.VISIBILITY_TARGETS_INCONSISTENT);
        }
    }

    /**
     * RECRUITMENT_PUBLISHED の受信者（配信対象ユーザー）を解決する。通知は作らない（Issue #2997）。
     */
    private List<Long> resolvePublishedRecipients(
            RecruitmentListingEntity listing,
            List<RecruitmentDistributionTargetEntity> targets) {
        String scopeTypeName = listing.getScopeType().name();
        Long scopeId = listing.getScopeId();

        Set<Long> notifiedUserIds = new LinkedHashSet<>();

        for (RecruitmentDistributionTargetEntity target : targets) {
            List<Long> userIds;
            switch (target.getTargetType()) {
                case MEMBERS, SUPPORTERS -> userIds = roleService.listScopeRoleHolderIds(scopeTypeName, scopeId);
                case FOLLOWERS -> {
                    FollowerType followedType = listing.getScopeType() == RecruitmentScopeType.TEAM
                            ? FollowerType.TEAM : FollowerType.ORGANIZATION;
                    userIds = followService.listUserFollowerIds(followedType, scopeId, MAX_FOLLOWER_RECIPIENTS);
                }
                case PUBLIC_FEED -> {
                    // PUBLIC_FEED は通知ではなく公開フィード掲載のため個別通知はしない
                    userIds = List.of();
                }
                default -> userIds = List.of();
            }
            notifiedUserIds.addAll(userIds);
        }
        // CMP-261124-0159 PR-N（F00 §20.5.4・AC-0159-38）: 非公開チームの募集は、メンバー・サポーター・フォロワーのどの配信対象でも
        // 正式メンバー以上にだけ知らせる（サポーター宛ては空集合になる）。公開側・組織は従来どおり。
        return new ArrayList<>(roleService.restrictToTeamContentAudience(scopeTypeName, scopeId, notifiedUserIds));
    }

    // ===========================================
    // §5.6 予約ライン衝突チェック (Phase 4 で本実装)
    // ===========================================

    /**
     * Phase 1 ではスタブ。常に false (衝突なし) を返す。
     * Phase 4 で reservation_lines / 既存 recruitment_listings との衝突を SQL で判定する予定。
     */
    // ===========================================
    // §Phase4 全体検索
    // ===========================================

    /**
     * Phase 4 全体検索 — 認証不要。
     * startFrom / startTo は ISO8601 文字列 or null。
     * null の場合は条件を無視する（全期間）。
     */
    public Page<RecruitmentListingSummaryResponse> searchPublicListings(
            Long categoryId, Long subcategoryId,
            String startFrom, String startTo,
            String participationType,
            String keyword, String location,
            Pageable pageable) {
        LocalDateTime fromDt = startFrom != null ? LocalDateTime.parse(startFrom) : null;
        LocalDateTime toDt = startTo != null ? LocalDateTime.parse(startTo) : null;
        // 呼び出し側（Controller）で trim・空文字→null 済み。ここで LIKE ワイルドカード
        // （% / _ / \）をエスケープしてフィルタ無効化を防ぐ（JPQL の ESCAPE '\' と対）。null は透過。
        String escapedKeyword = LikeEscapeUtil.escape(keyword);
        String escapedLocation = LikeEscapeUtil.escape(location);
        Page<RecruitmentListingEntity> page = listingRepository.searchPublicListings(
                categoryId, subcategoryId, fromDt, toDt, participationType,
                escapedKeyword, escapedLocation, pageable);
        return page.map(mapper::toListingSummaryResponse);
    }

    // ===========================================
    // §5.6 予約ライン衝突チェック (Phase 4 本実装)
    // ===========================================

    /**
     * §5.6 予約ライン衝突チェック。
     * 同じ予約ライン上の既存募集（キャンセル以外）と時間帯が重複するか確認する。
     * excludeId は更新時に自分自身を除外するために使用。新規作成時は null を渡す。
     */
    private boolean checkLineCollision(Long lineId, LocalDateTime startAt, LocalDateTime endAt) {
        if (lineId == null || startAt == null || endAt == null) {
            return false;
        }
        return listingRepository.countOverlappingByLine(lineId, startAt, endAt, null) > 0;
    }

    /** null または空白文字列なら {@code true}（F22.1 地域コード未指定判定）。 */
    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    // ===========================================
    // F22.1 市 Phase 2 D: 複数地域募集（N:N）ヘルパー
    // ===========================================

    /**
     * 作成リクエストから複数地域を解決・検証する（後方互換 + team 既定補完）。
     *
     * <ol>
     *   <li>{@code request.regions} 指定（非 null かつ非空）→ それを正規化・重複排除して返す</li>
     *   <li>未指定 → 単一 {@code prefectureCode}/{@code cityCode} を 1 ペアとして扱う（後方互換）。
     *       scope=TEAM かつ単一指定も無ければ team の地域で既定補完（足場C）。</li>
     * </ol>
     *
     * @return 正規化・重複排除済みの地域リスト（空＝地域を問わない札）
     */
    private List<MarketRegionValidator.ResolvedRegion> resolveCreateRegions(
            RecruitmentScopeType scopeType, Long scopeId, CreateRecruitmentListingRequest request) {
        // (1) regions 明示指定が優先。
        if (request.getRegions() != null && !request.getRegions().isEmpty()) {
            List<MarketRegionValidator.RegionPair> pairs = request.getRegions().stream()
                    .map(r -> new MarketRegionValidator.RegionPair(r.prefectureCode(), r.cityCode()))
                    .toList();
            return marketRegionValidator.validateAndNormalizeAll(pairs);
        }

        // (2) 後方互換: 単一フィールド + team 既定補完。
        String requestedPrefectureCode = request.getPrefectureCode();
        String requestedCityCode = request.getCityCode();
        if (scopeType == RecruitmentScopeType.TEAM
                && isBlank(requestedPrefectureCode) && isBlank(requestedCityCode)) {
            var teamRegion = teamService.findRegionCodes(scopeId);
            if (teamRegion.isPresent()) {
                requestedPrefectureCode = teamRegion.get().prefectureCode();
                requestedCityCode = teamRegion.get().cityCode();
            }
        }
        MarketRegionValidator.ResolvedRegion single =
                marketRegionValidator.validateAndNormalize(requestedPrefectureCode, requestedCityCode);
        if (single.prefectureCode() == null && single.cityCode() == null) {
            return List.of();
        }
        return List.of(single);
    }

    /**
     * 編集リクエストから複数地域を解決・検証する（後方互換）。
     *
     * <ul>
     *   <li>{@code regions} 非 null（空配列含む）→ それを正規化（空配列はクリア = 空リスト）</li>
     *   <li>{@code regions} null かつ単一フィールドいずれか指定 → 1 ペアとして正規化（後方互換）</li>
     *   <li>いずれも未指定 → {@code null} を返す（地域変更なしの意）</li>
     * </ul>
     *
     * @return 正規化済みの地域リスト（地域変更なしは {@code null}・クリアは空リスト）
     */
    private List<MarketRegionValidator.ResolvedRegion> resolveUpdateRegions(
            UpdateRecruitmentListingRequest request) {
        if (request.getRegions() != null) {
            List<MarketRegionValidator.RegionPair> pairs = request.getRegions().stream()
                    .map(r -> new MarketRegionValidator.RegionPair(r.prefectureCode(), r.cityCode()))
                    .toList();
            return marketRegionValidator.validateAndNormalizeAll(pairs);
        }
        if (request.getPrefectureCode() != null || request.getCityCode() != null) {
            MarketRegionValidator.ResolvedRegion single =
                    marketRegionValidator.validateAndNormalize(
                            request.getPrefectureCode(), request.getCityCode());
            if (single.prefectureCode() == null && single.cityCode() == null) {
                return List.of();
            }
            return List.of(single);
        }
        return null;
    }

    /**
     * 札の地域中間表を全置換する（friendTargets の replace パターン踏襲）。
     * 検証済みの地域リストを前提とする。空リストは全削除のみ（地域を問わない札）。
     *
     * @param listingId 札ID
     * @param regions   正規化済みの地域リスト
     */
    private void replaceListingRegions(
            Long listingId, List<MarketRegionValidator.ResolvedRegion> regions) {
        listingRegionRepository.deleteByListingId(listingId);
        if (regions == null || regions.isEmpty()) {
            return;
        }
        for (MarketRegionValidator.ResolvedRegion r : regions) {
            // 県必須: 中間表は prefecture_code NOT NULL。validateAndNormalize が補完済み。
            listingRegionRepository.save(
                    com.mannschaft.app.recruitment.entity.RecruitmentListingRegionEntity.of(
                            listingId, r.prefectureCode(), r.cityCode()));
        }
    }

    // ===========================================
    // §5.1 CHECK 制約相当の防御的検証
    // ===========================================

    private void validateListingFields(
            LocalDateTime startAt, LocalDateTime endAt,
            LocalDateTime applicationDeadline, LocalDateTime autoCancelAt,
            Integer capacity, Integer minCapacity,
            Boolean paymentEnabled, Integer price) {
        if (minCapacity > capacity) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_CAPACITY);
        }
        if (!startAt.isBefore(endAt)) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_EVENT_TIME_RANGE);
        }
        if (!applicationDeadline.isBefore(startAt)) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_APPLICATION_DEADLINE);
        }
        if (autoCancelAt.isAfter(applicationDeadline)) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_AUTO_CANCEL_AT);
        }
        if (Boolean.TRUE.equals(paymentEnabled) && price == null) {
            throw new BusinessException(RecruitmentErrorCode.PRICE_REQUIRED);
        }
    }

    /**
     * F22.1 市 謝礼決済: 受領主体（payeeKind/payeeUserId）を検証し、正規化した {@code payeeUserId} を返す
     * （02_api_design §3 / 01_data_model §4.1・DB chk_rl_payee / chk_rl_payee_user 相当）。
     *
     * <p>検証規約:</p>
     * <ul>
     *   <li>{@code paymentEnabled=true} かつ {@code payeeKind} 未指定 → {@code PAYMENT_C011 PAYEE_REQUIRED}</li>
     *   <li>{@code payeeKind=USER} かつ {@code payeeUserId} 未指定 → {@code PAYMENT_C012 PAYEE_USER_REQUIRED}</li>
     *   <li>{@code payeeKind=USER} の {@code payeeUserId} が札主 scope 非所属 → {@code PAYMENT_C013 PAYEE_NOT_IN_SCOPE}
     *       （個人受領者は札主に紐づく者に限定・IDOR 防止）</li>
     *   <li>{@code payeeKind=TEAM/ORG} が札主 scope_type と不一致（例: TEAM 札に ORG 指定）→ {@code PAYMENT_C013}
     *       （TEAM/ORG は札主自身の scope が受領するため scope_type と一致必須・01 §4.1）</li>
     * </ul>
     *
     * <p>{@code paymentEnabled=false} のとき payee は無視する（呼出側で payeeKind=null に倒す）。
     * 戻り値は CHECK 整合を取った {@code payeeUserId}（非 USER は常に {@code null}）。</p>
     *
     * @param scopeType      札主スコープ種別（{@code TEAM}/{@code ORGANIZATION}）
     * @param scopeId        札主スコープ ID
     * @param paymentEnabled 実効 payment_enabled
     * @param payeeKind      受領主体種別（{@code USER}/{@code TEAM}/{@code ORG}・null 可）
     * @param payeeUserId    {@code payeeKind=USER} の受領者（null 可）
     * @return CHECK 整合を取った {@code payeeUserId}（非 USER または決済無効なら {@code null}）
     */
    /**
     * TEAM/ORGANIZATION の既存認可を温存しつつ、PERSONAL は本人だけに束縛する。
     * scopeId だけでは不十分なため、既存札では createdBy との三者一致も確認する。
     */
    private void checkListingManagementAccess(
            RecruitmentScopeType scopeType, Long scopeId, Long userId, Long createdBy) {
        if (scopeType == RecruitmentScopeType.GLOBAL) {
            throw new BusinessException(RecruitmentErrorCode.INVALID_STATE_TRANSITION);
        }
        if (scopeType == RecruitmentScopeType.PERSONAL) {
            if (!scopeId.equals(userId) || (createdBy != null && !createdBy.equals(userId))) {
                throw new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
            }
            return;
        }
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType.name());
    }

    private void validatePersonalCreate(
            RecruitmentScopeType scopeType, Long userId, CreateRecruitmentListingRequest request) {
        if (scopeType != RecruitmentScopeType.PERSONAL) {
            return;
        }
        if (Boolean.TRUE.equals(request.getPaymentEnabled())
                || request.getPayeeKind() != null || request.getPayeeUserId() != null) {
            throw new BusinessException(com.mannschaft.app.market.MarketErrorCode.PERSONAL_PAYMENT_DISABLED);
        }
        if (request.getVisibility() != RecruitmentVisibility.SCOPE_ONLY
                && request.getVisibility() != RecruitmentVisibility.PUBLIC
                && request.getVisibility() != RecruitmentVisibility.SELECTED_SCOPES) {
            throw new BusinessException(com.mannschaft.app.market.MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
        }
        validatePersonalAudienceScopes(userId, request.getVisibility(), request.getAudienceScopes(), false);
    }

    private void validatePersonalUpdate(
            RecruitmentListingEntity entity, Long userId, UpdateRecruitmentListingRequest request) {
        if (entity.getScopeType() != RecruitmentScopeType.PERSONAL) {
            return;
        }
        validatePersonalPaymentState(entity);
        if (Boolean.TRUE.equals(request.getPaymentEnabled())
                || request.getPayeeKind() != null || request.getPayeeUserId() != null) {
            throw new BusinessException(MarketErrorCode.PERSONAL_PAYMENT_DISABLED);
        }
        RecruitmentVisibility effectiveVisibility = request.getVisibility() == null
                ? entity.getVisibility() : request.getVisibility();
        if (effectiveVisibility != RecruitmentVisibility.SCOPE_ONLY
                && effectiveVisibility != RecruitmentVisibility.PUBLIC
                && effectiveVisibility != RecruitmentVisibility.SELECTED_SCOPES) {
            throw new BusinessException(com.mannschaft.app.market.MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
        }
        boolean hasStoredScopes = audienceScopeRepository.countByListingId(entity.getId()) > 0;
        validatePersonalAudienceScopes(
                userId, effectiveVisibility, request.getAudienceScopes(), hasStoredScopes);
    }

    private void validatePersonalPaymentState(RecruitmentListingEntity entity) {
        if (Boolean.TRUE.equals(entity.getPaymentEnabled())
                || entity.getPayeeKind() != null || entity.getPayeeUserId() != null) {
            throw new BusinessException(MarketErrorCode.PERSONAL_PAYMENT_DISABLED);
        }
    }

    /** 公開先は本人の現在の active user_roles ∪ memberships に限る。 */
    private void validatePersonalAudienceScopes(
            Long userId,
            RecruitmentVisibility visibility,
            List<AudienceScopeRequest> requestedScopes,
            boolean hasStoredScopes) {
        if (visibility == RecruitmentVisibility.SELECTED_SCOPES) {
            if (requestedScopes == null) {
                if (!hasStoredScopes) {
                    throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
                }
                return;
            }
            if (requestedScopes.isEmpty()) {
                throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
            }
            Set<Long> activeTeamIds = new LinkedHashSet<>(membershipScopeQueryService.findActiveTeamIds(userId));
            Set<Long> activeOrganizationIds = new LinkedHashSet<>(
                    membershipScopeQueryService.findActiveOrganizationIds(userId));
            Set<String> seen = new LinkedHashSet<>();
            for (AudienceScopeRequest scope : requestedScopes) {
                if (scope == null || scope.scopeType() == null || scope.scopeId() == null
                        || scope.scopeId() <= 0) {
                    throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
                }
                boolean active = scope.scopeType() == RecruitmentAudienceScopeType.TEAM
                        ? activeTeamIds.contains(scope.scopeId())
                        : activeOrganizationIds.contains(scope.scopeId());
                if (!active || !seen.add(scope.scopeType() + ":" + scope.scopeId())) {
                    throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
                }
            }
            return;
        }
        if (requestedScopes != null && !requestedScopes.isEmpty()) {
            throw new BusinessException(MarketErrorCode.PERSONAL_VISIBILITY_NOT_ALLOWED);
        }
    }

    private void replacePersonalAudienceScopesIfNeeded(
            RecruitmentListingEntity entity, UpdateRecruitmentListingRequest request) {
        RecruitmentVisibility effectiveVisibility = request.getVisibility() == null
                ? entity.getVisibility() : request.getVisibility();
        if (effectiveVisibility != RecruitmentVisibility.SELECTED_SCOPES) {
            audienceScopeRepository.deleteByListingId(entity.getId());
            return;
        }
        if (request.getAudienceScopes() != null) {
            replaceAudienceScopes(entity.getId(), request.getAudienceScopes());
        }
    }

    private void replaceAudienceScopes(Long listingId, List<AudienceScopeRequest> scopes) {
        audienceScopeRepository.deleteByListingId(listingId);
        if (scopes == null) {
            return;
        }
        for (AudienceScopeRequest scope : scopes) {
            audienceScopeRepository.save(RecruitmentListingAudienceScopeEntity.of(
                    listingId, scope.scopeType(), scope.scopeId()));
        }
    }

    private Long validateAndNormalizePayee(
            RecruitmentScopeType scopeType, Long scopeId,
            boolean paymentEnabled, String payeeKind, Long payeeUserId) {
        // 決済無効札では payee を保持しない（CHECK: payment_enabled=FALSE ⇒ 制約なし。安全側で全 null）。
        if (!paymentEnabled) {
            return null;
        }
        if (payeeKind == null || payeeKind.isBlank()) {
            throw new BusinessException(ConnectPaymentErrorCode.PAYEE_REQUIRED);
        }
        switch (payeeKind) {
            case "USER" -> {
                if (payeeUserId == null) {
                    throw new BusinessException(ConnectPaymentErrorCode.PAYEE_USER_REQUIRED);
                }
                // IDOR 防止: 個人受領者は札主 scope の所属者に限定する（02 §3 PAYMENT_C013）。
                // 操作者の認可ではなく受領者の所属というデータ検証なので、認可層（AccessControlService）ではなく
                // 所属の照会（MembershipScopeQueryService。判定源は isMember と同じ memberships の left_at IS NULL）で行う。
                // tx 本体（update 等）から認可クラスへ届く経路を作らないため（CMP-260923-0954 W5 / AC-15）。
                // TEAM / ORGANIZATION 以外のスコープには所属が無いので不所属扱い。
                // ※ 別メソッドへ切り出さない: クラスが tx のため、切り出した private メソッドも D-3T の入口になり
                //   凍結ストアに新しい行（入口×Repository）が増える。
                boolean payeeInScope;
                if (scopeType == RecruitmentScopeType.TEAM) {
                    payeeInScope = membershipScopeQueryService.findCurrentMembershipTeamIds(payeeUserId)
                            .contains(scopeId);
                } else if (scopeType == RecruitmentScopeType.ORGANIZATION) {
                    payeeInScope = membershipScopeQueryService.findCurrentMembershipOrganizationIds(payeeUserId)
                            .contains(scopeId);
                } else {
                    payeeInScope = false;
                }
                if (!payeeInScope) {
                    throw new BusinessException(ConnectPaymentErrorCode.PAYEE_NOT_IN_SCOPE);
                }
                return payeeUserId;
            }
            case "TEAM" -> {
                // TEAM 受領は札主自身の scope が TEAM のときのみ整合する（01 §4.1）。
                if (scopeType != RecruitmentScopeType.TEAM) {
                    throw new BusinessException(ConnectPaymentErrorCode.PAYEE_NOT_IN_SCOPE);
                }
                return null; // 非 USER は payee_user_id を NULL に正規化（chk_rl_payee_user）
            }
            case "ORG" -> {
                // payee_kind=ORG は RecruitmentScopeType.ORGANIZATION に対応（文字列不一致・設計書 §4.1 実装注意）。
                if (scopeType != RecruitmentScopeType.ORGANIZATION) {
                    throw new BusinessException(ConnectPaymentErrorCode.PAYEE_NOT_IN_SCOPE);
                }
                return null;
            }
            default -> throw new BusinessException(ConnectPaymentErrorCode.PAYEE_REQUIRED);
        }
    }
}
