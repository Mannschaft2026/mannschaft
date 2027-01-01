package com.mannschaft.app.organization.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.duplicatename.DuplicateNameCandidate;
import com.mannschaft.app.common.duplicatename.DuplicateNameGuardService;
import com.mannschaft.app.common.duplicatename.DuplicateNameNormalizer;
import com.mannschaft.app.common.duplicatename.DuplicateNameScopeKind;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.common.util.SlugAllocator;
import com.mannschaft.app.common.util.SlugGenerator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import com.mannschaft.app.common.util.SlugValidator;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.entity.OrganizationSlugHistoryEntity;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.organization.repository.OrganizationSlugHistoryRepository;
import com.mannschaft.app.common.dto.SlugAvailabilityResponse;
import com.mannschaft.app.common.dto.SlugResolveResponse;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.event.PersonalInviteScopeClosedEvent;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.organization.dto.AncestorsResponse;
import com.mannschaft.app.organization.dto.ChildrenResponse;
import com.mannschaft.app.organization.dto.CreateOrganizationRequest;
import com.mannschaft.app.organization.dto.OrgAllMembersResponse;
import com.mannschaft.app.organization.dto.OrganizationResponse;
import com.mannschaft.app.organization.dto.OrganizationSummaryResponse;
import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.AdminRoleMutationLockService;
import com.mannschaft.app.role.dto.MemberResponse;
import com.mannschaft.app.organization.event.OrganizationCreatedEvent;
import com.mannschaft.app.organization.event.OrganizationArchivedEvent;
import com.mannschaft.app.organization.event.OrganizationDeletedEvent;
import com.mannschaft.app.organization.event.OrganizationReopenedEvent;
import com.mannschaft.app.organization.teamgroup.repository.OrgTeamGroupRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.query.ScopeMemberCountSql;
import com.mannschaft.app.membership.service.MembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Pageable;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;

/**
 * 組織管理サービス（ファサード）。
 *
 * <p>組織自身の CRUD・アーカイブ・検索・復元・監査イベント発行を直接担い、
 * メンバー / フォロー / 所属チーム参照は {@link OrganizationMembershipService} へ、
 * 祖先・子組織の階層参照は {@link OrganizationHierarchyService} へ委譲する。
 * Controller・テストからの呼び出し interface は分割前と完全に同一。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class OrganizationService {

    private final OrganizationRepository organizationRepository;
    private final OrganizationSlugHistoryRepository organizationSlugHistoryRepository;
    private final UserRoleRepository userRoleRepository;
    private final RoleRepository roleRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final OrganizationMembershipService organizationMembershipService;
    private final OrganizationHierarchyService organizationHierarchyService;
    private final MembershipService membershipService;
    private final MediaUrlResolver mediaUrlResolver;
    private final AdminRoleMutationLockService adminRoleMutationLockService;
    private final DuplicateNameGuardService duplicateNameGuardService;
    private final OrgTeamGroupRepository orgTeamGroupRepository;
    private final java.time.Clock clock;

    /** 既存の越境依存が凍結されているコンストラクタ署名を維持する。 */
    @Autowired
    private ScopeLifecycleLockService scopeLifecycleLockService;

    /**
     * 組織 ID 群の表示名とアイコン URL をまとめて返す（SQL 1 本・CMP-261103-1225 の N+1 解消用）。
     *
     * <p>個人ダッシュボードの「今後の予定」が予定ごとに {@code organizationRepository.findById} で
     * 名前とアイコンを引いていたのを置き換える。{@code findById} と同じ取得（{@code findAllById}）で、
     * 見つかる範囲も同一である。Entity は外へ渡さない。</p>
     *
     * @param ids 組織 ID 群（null・空なら空 Map）
     * @return 組織 ID → 名前・アイコン（見つかったものだけ）
     */
    public Map<Long, com.mannschaft.app.organization.dto.OrganizationNameIconView> getNameIconsByIds(
            Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, com.mannschaft.app.organization.dto.OrganizationNameIconView> result = new java.util.HashMap<>();
        for (OrganizationEntity org : organizationRepository.findAllById(ids)) {
            result.put(org.getId(), new com.mannschaft.app.organization.dto.OrganizationNameIconView(
                    org.getId(), org.getName(), org.getIconUrl()));
        }
        return result;
    }

    /**
     * 組織を作成し、作成者をADMINロールで紐付ける。
     */
    @Transactional
    // TODO: OrganizationドメインとAuthドメイン・Roleドメインをまたいでいる。将来はOrganizationCreatedEventで分離予定
    public ApiResponse<OrganizationResponse> createOrganization(Long userId, CreateOrganizationRequest req) {
        // 運営アカウント（SYSTEM_ADMIN）は組織を作って所属（ADMIN）できない（戦役 Z-A PR2）。
        // 判定は OrganizationController が取引の外で済ませる（organization の取引を role へ越境させない。D-3T）。
        PlatformAccountAffiliationPolicy.assertJudgedAffiliatable(userId);
        OrganizationEntity.OrgType orgType = parseOrgType(req.getOrgType());

        // CMP-261021-0838: 作成者 user と ADMIN 定義行のロックは、同名確認の FOR UPDATE（name_trimmed 索引の
        // 間隙ロックを持つ）より先に取る。後から取ると、同時作成の一方がこのロックを待ちながら間隙ロックを持ち、
        // もう一方の organizations への INSERT がその間隙を待ってデッドロックする（名前が違っても起きる）。
        Optional<Long> adminRole = adminRoleMutationLockService.lockAdminRoleIdForCreation(userId);
        // CMP-260901-1538 柱③-A: 組織名の重複は一律ブロックせず、同名候補があれば
        // 409（候補一覧＋fingerprint）で確認を求める二段方式に切り替える（ORG_002 一律ブロックは撤去）。
        // 検分 P1-2 是正: 「候補再計算 → 作成」の全体をアドバイザリロック保持中に実行する
        // （TOCTOU 対策の設計判断は DuplicateNameGuardService の Javadoc を参照）。候補供給
        // コールバックはロッキングリード（FOR UPDATE）で最新のコミット済みデータを読む。
        return duplicateNameGuardService.checkForCreateAndRun(
                DuplicateNameScopeKind.ORGANIZATION,
                req.getName(),
                userId,
                req.isConfirmDuplicate(),
                req.getDuplicateNameFingerprint(),
                () -> organizationRepository.findActiveByNormalizedNameForUpdate(
                                DuplicateNameNormalizer.trimSpaces(req.getName()))
                        .stream()
                        .map(this::toDuplicateNameCandidate)
                        .toList(),
                () -> {
                    String slug = resolveSlugForCreate(req.getSlug(), req.getName());
                    OrganizationEntity org = OrganizationEntity.builder()
                            .name(req.getName())
                            .slug(slug)
                            .orgType(orgType)
                            .prefecture(req.getPrefecture())
                            .city(req.getCity())
                            .visibility(req.getVisibility() != null
                                    ? EnumInputParser.parse(OrganizationEntity.Visibility.class, req.getVisibility(), "visibility")
                                    : OrganizationEntity.Visibility.PRIVATE)
                            .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                            .parentOrganizationId(req.getParentOrganizationId())
                            .supporterEnabled(false)
                            .build();
                    Long adminRoleId = adminRole.orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_005));
                    try {
                        organizationRepository.save(org);
                    } catch (DataIntegrityViolationException e) {
                        // 並行作成で採番直後に同じ slug を取られた場合。同一トランザクションは破棄されるため同一 TX 内の再採番は
                        // できない（REQUIRES_NEW で組織だけ別コミットすると後続失敗で孤児組織が残り原子性が崩れる）。
                        // 500 ではなく 409 で再試行を促す。指定 slug の衝突は ORG_062、自動採番分の競合は ORG_071。
                        if (SlugAllocator.isUniqueViolation(e, "uq_organizations_slug")) {
                            boolean userSpecified = SlugValidator.isProvided(req.getSlug());
                            throw new BusinessException(userSpecified ? OrgErrorCode.ORG_062 : OrgErrorCode.ORG_071);
                        }
                        throw e;
                    }

                    // 作成者をADMINロールで紐付ける
                    UserRoleEntity userRole = UserRoleEntity.builder()
                            .userId(userId)
                            .roleId(adminRoleId)
                            .organizationId(org.getId())
                            .build();
                    userRoleRepository.save(userRole);

                    // F00.5 認可基盤根治: memberships にも MEMBER として入会させる。
                    // 認可（AccessControlService.isMember）は memberships を真実の源とするため、
                    // user_roles だけでは作成者本人が自組織から 403 で締め出される構造的欠陥を防ぐ。
                    // 権限ロール（ADMIN）は user_roles が担い、membership は在籍有無のみ表す（role_kind=MEMBER）。
                    MembershipCreateRequest membershipReq = new MembershipCreateRequest();
                    membershipReq.setUserId(userId);
                    membershipReq.setScopeType(ScopeType.ORGANIZATION);
                    membershipReq.setScopeId(org.getId());
                    membershipReq.setRoleKind(RoleKind.MEMBER);
                    membershipReq.setSource("ORG_CREATE");
                    membershipService.join(membershipReq);

                    // 監査ログ用イベント発行
                    eventPublisher.publishEvent(new OrganizationCreatedEvent(userId, org.getId(), org.getName()));

                    log.info("組織作成完了: orgId={}, userId={}", org.getId(), userId);
                    // 作成直後の組織にサポーターはまだいないため集計クエリを発行せず 0 を返す
                    return ApiResponse.of(toResponse(org, 1, new OrganizationResponse.OrgSocialDto(0L)));
                });
    }

    /**
     * 組織種別の入力値を enum に変換する。未知値は入力不備として扱う。
     */
    private OrganizationEntity.OrgType parseOrgType(String raw) {
        try {
            return OrganizationEntity.OrgType.valueOf(raw);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(CommonErrorCode.COMMON_001, ex);
        }
    }

    /**
     * 組織を slug（URL識別子）で取得する。
     *
     * <p>Phase 4-E: Valkey にて 10 分キャッシュ。更新・削除時に自動無効化される。</p>
     */
    @Cacheable(value = "org-detail", keyGenerator = "detailCacheKeyGenerator")
    public ApiResponse<OrganizationResponse> getOrganization(String slug) {
        OrganizationEntity org = findOrganizationBySlugOrThrow(slug);
        Long orgId = org.getId();
        List<Long> scopeIds = new ArrayList<>(1);
        scopeIds.add(orgId);
        int memberCount = ScopeMemberCountSql.toCountMap(
                organizationRepository.countLiveMembersByScopeIds(scopeIds)).getOrDefault(orgId, 0L).intValue();
        return ApiResponse.of(toResponse(org, memberCount, null));
    }

    /**
     * slug から内部 BIGINT ID を解決する（Controller から他の Service メソッドに渡す用）。
     *
     * @param slug URL 識別子（カスタムスラッグ）
     * @return 内部 BIGINT ID
     */
    public Long resolveOrgId(String slug) {
        return findOrganizationBySlugOrThrow(slug).getId();
    }

    /** SYSTEM_ADMIN認可後の復元専用。論理削除済みの ACTIVE 組織も解決する。 */
    @Transactional(readOnly = false)
    public Long resolveOrgIdForRestore(String slug) {
        return organizationRepository.findActiveIdBySlugIncludingDeleted(slug)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }

    /**
     * 組織の存在確認・アーカイブ状態・表示名を軽量サマリとして返す。
     *
     * <p>他ドメイン（role の承諾型招待 F04.12 等）が「スコープ存在確認・アーカイブ判定・
     * スコープ名解決」に使う read-only な横断クエリ。クロスドメインで Entity を直接渡さない方針
     * （CLAUDE.md 原則 1・原則 5）のため、{@link OrganizationSummary}（必要フィールドのみの軽量 DTO）
     * として公開する。</p>
     *
     * <p>論理削除済み組織は取得対象外（空を返す＝存在しない扱い）。</p>
     *
     * @param organizationId 組織 ID
     * @return 組織サマリ。存在しない／論理削除済みの場合は空。
     */
    @Transactional(readOnly = true)
    public java.util.Optional<OrganizationSummary> findOrganizationSummary(Long organizationId) {
        return organizationRepository.findById(organizationId)
                .map(org -> new OrganizationSummary(
                        org.getName(), org.getArchivedAt() != null));
    }

    /**
     * 論理削除済みを含めて、組織名と「終了しているか（アーカイブ済みまたは論理削除済み）」を返す。
     *
     * <p>会費の通知（CMP-261203-1520）が、組織削除をきっかけにした通知でも団体名を出すために使う
     * （{@link #findOrganizationSummary(Long)} は {@code @SQLRestriction} で削除済みを返さない）。
     * 通常の存在確認・認可には使わない。行が無ければ空。</p>
     *
     * @param organizationId 組織 ID
     * @return 名前と終了状態。行が無ければ空
     */
    @Transactional(readOnly = true)
    public java.util.Optional<OrganizationClosureSummary> findOrganizationClosureSummaryIncludingDeleted(
            Long organizationId) {
        return organizationRepository.findByIdIncludingDeleted(organizationId)
                .map(org -> new OrganizationClosureSummary(
                        org.getName(), org.getArchivedAt() != null || org.getDeletedAt() != null));
    }

    /**
     * 組織の名前と終了状態（他ドメイン公開用）。
     *
     * @param name   組織表示名
     * @param closed アーカイブ済みまたは論理削除済みか
     */
    public record OrganizationClosureSummary(String name, boolean closed) {
    }

    /**
     * 組織の軽量サマリ（他ドメイン公開用）。
     *
     * @param name     組織表示名
     * @param archived アーカイブ済みか（{@code archived_at} が非 NULL）
     */
    public record OrganizationSummary(String name, boolean archived) {
    }

    /**
     * 柱③-A 参加申請（join request）向けの軽量サマリ。
     *
     * <p>他ドメイン（joinrequest）が「PUBLIC な ACTIVE 組織か」を判定するための read-only な
     * 横断クエリ。論理削除済み組織は取得対象外（空を返す＝存在しない扱い＝存在秘匿）。</p>
     *
     * @param organizationId 組織 ID
     * @return 参加可否サマリ。存在しない／論理削除済みの場合は空。
     */
    @Transactional(readOnly = true)
    public java.util.Optional<JoinabilitySummary> findJoinabilitySummary(Long organizationId) {
        return organizationRepository.findById(organizationId)
                .map(org -> new JoinabilitySummary(
                        org.getName(),
                        org.getArchivedAt() != null,
                        org.getVisibility() == OrganizationEntity.Visibility.PUBLIC,
                        org.getLifecycleStatus() == OrganizationEntity.LifecycleStatus.PROVISIONED,
                        org.getSlug()));
    }

    /**
     * 参加申請可否サマリ（他ドメイン公開用）。
     *
     * @param name        組織表示名
     * @param archived    アーカイブ済みか
     * @param isPublic    可視性が PUBLIC か
     * @param provisioned PROVISIONED（承諾前の事前作成状態）か
     * @param slug        URL 識別子（公開ページ・招待管理画面への導線用。CMP-261107-1833）
     */
    public record JoinabilitySummary(String name, boolean archived, boolean isPublic, boolean provisioned,
                                     String slug) {

        /** slug を使わない呼び出し元向け（slug は null）。 */
        public JoinabilitySummary(String name, boolean archived, boolean isPublic, boolean provisioned) {
            this(name, archived, isPublic, provisioned, null);
        }

        public boolean joinable() {
            return !archived && !provisioned && isPublic;
        }
    }

    /**
     * 数値スコープIDについて、従来のslug解決と同じ未削除かつACTIVEの境界を確認する。
     * アーカイブ状態や公開範囲は判定しない。
     *
     * @param orgId 組織内部ID
     * @throws BusinessException 不在・論理削除済み・PROVISIONEDの場合（ORG_001）
     */
    @Transactional(readOnly = true)
    public void assertActiveOrganizationExists(Long orgId) {
        OrganizationEntity org = findOrganizationOrThrow(orgId);
        if (org.getLifecycleStatus() != OrganizationEntity.LifecycleStatus.ACTIVE) {
            throw new BusinessException(OrgErrorCode.ORG_001);
        }
    }

    /**
     * スラッグから組織の内部 ID を引く（論理削除済みは除く。ライフサイクル状態は問わない）。
     *
     * <p>他ドメイン（cms）が OrganizationRepository を直接注入せず、
     * 本 Service 経由でスラッグを内部 ID へ解決するための窓口（番人 D-5・D-3）。
     * 判定条件は {@code findBySlugAndDeletedAtIsNull} と同一。</p>
     *
     * @param slug 組織のスラッグ
     * @return 組織の内部 ID。不在・論理削除済み・slug が null なら空
     */
    public Optional<Long> findIdBySlug(String slug) {
        if (slug == null) {
            return Optional.empty();
        }
        return organizationRepository.findBySlugAndDeletedAtIsNull(slug).map(e -> e.getId());
    }

    /**
     * F06.4 公開活動記録: 他ドメインが「この組織は匿名公開してよいか」を判定するための横断 SPI。
     *
     * <p>公開コンテンツ（活動記録など）を匿名公開する経路は、コンテンツ自身が PUBLIC でも
     * <b>親スコープが非公開・凍結・停止なら 404 にしなければならない</b>
     * （親を見ないと「非公開組織の中身が PUBLIC 設定のまま漏れる」）。
     * 判定条件は {@link OrganizationRepository#findPublicOrganizationById(Long)} と同一の正準
     * （{@code visibility=PUBLIC} かつ {@code archivedAt IS NULL}、
     * {@code @SQLRestriction} により {@code deletedAt IS NULL}）。</p>
     *
     * <p>クロスドメイン Entity 参照を持ち込まないため（CLAUDE.md ドメイン境界の原則・番人 D-1）、
     * {@link OrganizationEntity} ではなく<b>組織名のみ</b>を返す。呼び出し側はこれを
     * {@code PublicScopeRef}（公開用スコープ参照 DTO）に詰め替えて使う。</p>
     *
     * @param orgId 対象組織 ID
     * @return 公開してよい組織の表示名。非公開 / 凍結 / 削除済み / 不在なら空
     */
    public Optional<String> findPublicOrganizationNameById(Long orgId) {
        if (orgId == null) {
            return Optional.empty();
        }
        return organizationRepository.findPublicOrganizationById(orgId)
                .map(OrganizationEntity::getName);
    }

    /**
     * 公開組織ページ用: タイムライン投稿を未ログインに公開する設定かを返す横断 SPI。
     *
     * <p>公開ページ（publicview）が {@link OrganizationEntity} の設定を直接読まずに済むよう、真偽値だけを返す
     * （Entity 参照を越境させない・番人 D-1）。非公開 / 凍結 / 削除済み / 不在の組織は false。</p>
     */
    public boolean isTimelinePostsPublicBySlug(String slug) {
        return slug != null && organizationRepository.findPublicOrganizationBySlug(slug)
                .map(OrganizationEntity::isTimelinePostsPublic)
                .orElse(false);
    }

    /**
     * 公開組織ページ用: チームからの加盟申請を受け付けているかを返す横断 SPI（F01.2.1 §10.3）。
     * 考え方は {@link #isTimelinePostsPublicBySlug(String)} と同じ（公開してよい組織だけを見る。
     * 非公開・不在は false で、存在オラクルにならない）。
     */
    public boolean isAcceptingTeamApplicationsBySlug(String slug) {
        return slug != null && organizationRepository.findPublicOrganizationBySlug(slug)
                .map(org -> Boolean.TRUE.equals(org.getTeamApplicationEnabled()))
                .orElse(false);
    }

    /**
     * 公開組織ページ用: イベントを未ログインに公開する設定かを返す横断 SPI。
     * 考え方は {@link #isTimelinePostsPublicBySlug(String)} と同じ。
     */
    public boolean isPublicEventsEnabledBySlug(String slug) {
        return slug != null && organizationRepository.findPublicOrganizationBySlug(slug)
                .map(OrganizationEntity::isPublicEventsEnabled)
                .orElse(false);
    }

    /**
     * 公開ページのリンク生成用に、公開してよい組織の ID → slug を一括で引く横断 SPI。
     *
     * <p>公開ページの URL 識別子は slug に一本化されている（F01.2.1 AC-A13）。数値 ID から
     * 公開ページ URL を作らせないため、呼び出し側（公開ユーザー投稿一覧など）は本メソッドで slug を得る。
     * 判定条件は {@link #findPublicOrganizationNameById(Long)} と同一（PUBLIC・ACTIVE・未 archive・未削除）。
     * 非公開 / 凍結 / 削除済み / 不在の組織はマップに含めない（存在オラクルを作らない）。</p>
     *
     * @param orgIds 対象組織 ID 群
     * @return 公開してよい組織の ID → slug
     */
    public Map<Long, String> findPublicOrganizationSlugsByIds(Collection<Long> orgIds) {
        if (orgIds == null || orgIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new java.util.HashMap<>();
        organizationRepository.findPublicOrganizationsByIds(orgIds)
                .forEach(o -> result.put(o.getId(), o.getSlug()));
        return result;
    }

    /**
     * 組織がサポーター受け入れを有効化していることを表明する。
     *
     * <p>{@code supporter_enabled} は「この組織がサポーター登録を受け付けるか」を表す
     * 運営者の意思表示であり、フロントエンドも本フラグでフォローボタンの表示を切り替えている
     * （{@code OrgPageHeader.vue}）。サーバ側でも同じ契約を強制し、無効化中の組織への
     * サポーター自己登録を {@code MEMBERSHIP_SUPPORTER_DISABLED}（403）で拒否する。</p>
     *
     * <p>チーム側の {@code TeamService#assertSupporterEnabled} と対の実装（双子構成）。</p>
     *
     * @param orgId 組織内部 ID
     * @throws BusinessException 組織が存在しない（ORG_001）/ サポーター機能が無効
     */
    public void assertSupporterEnabled(Long orgId) {
        OrganizationEntity org = organizationRepository.findById(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
        if (!Boolean.TRUE.equals(org.getSupporterEnabled())) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_SUPPORTER_DISABLED);
        }
    }

    /**
     * 指定 ID の組織が実在する（論理削除されていない）ことを確認する。
     *
     * <p>Controller が「リクエストボディで渡された組織 ID」を認可判定に使う前段で、
     * 対象の実在を 404（{@link OrgErrorCode#ORG_001}）で確定させるための入口。
     * 認可そのものは行わない（呼び出し元が {@code AccessControlService} に委譲する）。</p>
     *
     * @param orgId 組織 ID
     * @throws BusinessException 組織が存在しない / 論理削除済み（{@code ORG_001}）
     */
    public void assertOrganizationExists(Long orgId) {
        findOrganizationOrThrow(orgId);
    }

    /**
     * 組織名から一意スラッグを生成する。
     *
     * <p>ベーススラッグが使用済み（現役・論理削除済み・履歴予約。論理削除済みは永久予約）の場合は
     * 数値サフィックス (-1, -2, ...)、それでも埋まっていればランダムサフィックスで一意化する。
     * 日本語名など固定の {@code "team"} に落ちる名称は同時作成の衝突を避けるためランダムサフィックスを先に使う。
     * 採番を諦める場合は {@code ORG_071}（409）で、500 にしない。</p>
     *
     * @param name 組織名
     * @return 一意なスラッグ
     * @throws BusinessException 採番できなかった場合（ORG_071）
     */
    public String createUniqueSlug(String name) {
        return SlugAllocator.allocate(SlugGenerator.generate(name), this::isSlugReserved, OrgErrorCode.ORG_071);
    }

    /**
     * slug が使用不可か判定する（現役・論理削除済み・PROVISIONED の使用中 slug、および他組織の履歴予約）。
     *
     * <p>論理削除済み組織の slug は DB の一意索引（{@code uq_organizations_slug}）に残り、永久予約として再利用しない。</p>
     */
    private boolean isSlugReserved(String slug) {
        return organizationRepository.existsBySlugIncludingDeleted(slug)
                || organizationSlugHistoryRepository.existsByOldSlug(slug);
    }

    /**
     * 柱②-2 販促プロビジョニング専用: 組織を {@code PROVISIONED} 状態で事前作成する。
     *
     * <p>D-1/D-5（クロスドメイン Entity/Repository 参照禁止）に従い、{@code provisioning}
     * ドメインへ {@link OrganizationEntity}/{@link OrganizationRepository} を漏らさず、
     * この窓口経由で作成する。作成直後は ADMIN/membership を一切持たない
     * （招待承諾で初めて付与される）。可視性は常に {@code PRIVATE} 強制。</p>
     *
     * <p>CMP-260901-1538 柱③-A: 通常作成（{@link #createOrganization}）と同じ同名確認フローを通す。
     * PROVISIONED は常に PRIVATE のため候補は「存在のみ」開示となる。</p>
     *
     * @param name                     組織名
     * @param slug                     一意 slug（{@link #createUniqueSlug} 等で事前採番済みのもの）
     * @param actorUserId              作成操作者（SYSTEM_ADMIN）のユーザーID。fingerprint 束縛に使う
     * @param confirmDuplicate         同名候補の存在を確認済みとして作成を続行するか
     * @param duplicateNameFingerprint {@code confirmDuplicate=true} 時に返送する fingerprint
     * @return 作成した組織の ID
     */
    @Transactional
    public Long createProvisionedOrganization(String name, String slug, Long actorUserId,
            boolean confirmDuplicate, String duplicateNameFingerprint) {
        return duplicateNameGuardService.checkForCreateAndRun(
                DuplicateNameScopeKind.ORGANIZATION,
                name,
                actorUserId,
                confirmDuplicate,
                duplicateNameFingerprint,
                () -> organizationRepository.findActiveByNormalizedNameForUpdate(
                                DuplicateNameNormalizer.trimSpaces(name))
                        .stream()
                        .map(this::toDuplicateNameCandidate)
                        .toList(),
                () -> {
                    OrganizationEntity org = OrganizationEntity.builder()
                            .name(name)
                            .slug(slug)
                            .orgType(OrganizationEntity.OrgType.OTHER)
                            .visibility(OrganizationEntity.Visibility.PRIVATE)
                            .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                            .supporterEnabled(false)
                            .lifecycleStatus(OrganizationEntity.LifecycleStatus.PROVISIONED)
                            .build();
                    try {
                        organizationRepository.save(org);
                    } catch (DataIntegrityViolationException e) {
                        // 並行作成で採番直後に同じ slug を取られた場合。同一トランザクションは破棄されるため再採番はできないが、
                        // 500 ではなく 409（ORG_071）で再試行を促す。
                        if (SlugAllocator.isUniqueViolation(e, "uq_organizations_slug")) {
                            throw new BusinessException(OrgErrorCode.ORG_071);
                        }
                        throw e;
                    }
                    return org.getId();
                });
    }

    /**
     * 柱②-2/②-3 販促プロビジョニング専用: 指定組織が {@code PROVISIONED}（承諾前）かどうかを返す。
     * 存在しない組織は非プロビジョニング（false）扱いとする（呼び出し元が別途404等を判断する）。
     */
    public boolean isProvisioned(Long orgId) {
        return organizationRepository.findById(orgId).map(OrganizationEntity::isProvisioned).orElse(false);
    }

    /**
     * 組織が存在し、論理削除されていないか（非アクティブ組織の判定。ALIC-1 §2.3 / F00 §11.6）。
     * {@link OrganizationEntity} は {@code @SQLRestriction("deleted_at IS NULL")} のため、削除済みの組織は {@code findById} で返らない。
     */
    public boolean isActiveOrganization(Long orgId) {
        return organizationRepository.findById(orgId).isPresent();
    }

    /**
     * 組織の告知の本文を読ませない組織の ID を一括で返す（{@link #isProvisioned} または {@link #isActiveOrganization} が false の
     * いずれか。CMP-261231-1620。ダッシュボードの告知を本文プレビューと同じ所有スコープの判定で絞るため、組織の数によらず SQL 1 本）。
     *
     * @return 準備中・不在・論理削除の組織の ID
     */
    public java.util.Set<Long> findProvisionedOrInactiveIds(java.util.Collection<Long> orgIds) {
        if (orgIds == null || orgIds.isEmpty()) {
            return java.util.Set.of();
        }
        List<Long> ids = orgIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Set<Long> denied = new java.util.HashSet<>(ids);
        for (OrganizationEntity org : organizationRepository.findAllById(ids)) {
            if (!org.isProvisioned()) {
                denied.remove(org.getId());
            }
        }
        return denied;
    }

    /**
     * 柱②-2 販促プロビジョニング専用: 指定組織の {@code lifecycle_status} を
     * {@code PROVISIONED} から {@code ACTIVE} へ遷移させ、組織名を返す。
     * 存在しなければ empty。
     */
    @Transactional
    public Optional<String> activateProvisionedOrganization(Long orgId) {
        return organizationRepository.findById(orgId).map(org -> {
            org.activate();
            organizationRepository.save(org);
            return org.getName();
        });
    }

    /**
     * 柱②-2 販促プロビジョニング専用: 組織 ID から組織名を解決する（存在しなければ empty）。
     * 招待の表示名解決（下見/一覧/再送/取消）専用の軽量参照
     * （{@link #findPublicOrganizationNameById} と異なり可視性を問わない）。
     */
    public Optional<String> findNameById(Long orgId) {
        return organizationRepository.findById(orgId).map(OrganizationEntity::getName);
    }

    /**
     * 作成時の slug を解決する（村方式に統一）。
     *
     * <p>ユーザーが slug を指定した場合は形式・予約語・一意性を検証して採用する。
     * 未指定（null / 空文字）の場合は従来どおり {@link #createUniqueSlug(String)} で
     * 組織名から自動生成（提案フォールバック）する。自動生成は降格扱いだが破壊的変更ではない。</p>
     *
     * @param requestedSlug ユーザー入力 slug（null / 空文字可）
     * @param name          組織名（自動生成フォールバック用）
     * @return 採用する一意な slug
     * @throws BusinessException 形式不正（ORG_060）/ 予約語（ORG_061）/ 重複（ORG_062）
     */
    private String resolveSlugForCreate(String requestedSlug, String name) {
        if (!SlugValidator.isProvided(requestedSlug)) {
            return createUniqueSlug(name);
        }
        validateUserSlug(requestedSlug);
        return requestedSlug;
    }

    /**
     * CMP-260901-1538 柱③-A: 同名候補（{@link OrganizationEntity}）を確認要求 DTO へ変換する。
     * 可視性ルールに従い、PUBLIC のみ名称を開示し、それ以外（PRIVATE）は「存在のみ」を示す。
     */
    private DuplicateNameCandidate toDuplicateNameCandidate(OrganizationEntity candidate) {
        boolean nameVisible = candidate.getVisibility() == OrganizationEntity.Visibility.PUBLIC;
        return new DuplicateNameCandidate(
                String.valueOf(candidate.getId()),
                nameVisible,
                nameVisible ? candidate.getName() : null);
    }

    /**
     * ユーザー指定 slug の形式・予約語・一意性を検証する。村の {@code validateSlug} と同方式。
     *
     * @param slug ユーザー入力 slug（指定済み前提）
     * @throws BusinessException 形式不正（ORG_060）/ 予約語（ORG_061）/ 重複（ORG_062）
     */
    private void validateUserSlug(String slug) {
        if (!SlugValidator.isValidFormat(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_060);
        }
        if (SlugValidator.isReserved(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_061);
        }
        // 論理削除済み・PROVISIONED を含めて弾く（永久予約。uq_organizations_slug の一意制約違反で 500 になるのを防ぐ）
        if (organizationRepository.existsBySlugIncludingDeleted(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_062);
        }
        // F01.2 §5.9.5: 他組織の過去 slug（履歴予約）は恒久 301 を壊さないため使用不可。
        // 作成時は自組織という概念が無いので全履歴を対象に弾く。
        if (organizationSlugHistoryRepository.existsByOldSlug(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_063);
        }
    }

    /**
     * slug の可用性をチェックする（作成前のリアルタイム検証 API 用）。
     *
     * <p>形式不正・予約語・重複のいずれかに該当すれば {@code available=false} と理由コードを返す。
     * 例外は投げず、常に 200 で結果を返す。</p>
     *
     * @param slug チェック対象 slug
     * @return 可用性結果（available と reason）
     */
    public SlugAvailabilityResponse checkSlugAvailability(String slug) {
        if (!SlugValidator.isProvided(slug)) {
            return new SlugAvailabilityResponse(false, "SLUG_REQUIRED");
        }
        if (!SlugValidator.isValidFormat(slug)) {
            return new SlugAvailabilityResponse(false, "SLUG_INVALID_FORMAT");
        }
        if (SlugValidator.isReserved(slug)) {
            return new SlugAvailabilityResponse(false, "SLUG_RESERVED");
        }
        // 論理削除済みの slug も使用中として返す（永久予約）
        if (organizationRepository.existsBySlugIncludingDeleted(slug)) {
            return new SlugAvailabilityResponse(false, "SLUG_ALREADY_TAKEN");
        }
        // F01.2 §5.9.5: 他組織の過去 slug（履歴予約）は使用不可（恒久 301 保全）
        if (organizationSlugHistoryRepository.existsByOldSlug(slug)) {
            return new SlugAvailabilityResponse(false, "SLUG_RETIRED");
        }
        return new SlugAvailabilityResponse(true, null);
    }

    /**
     * F01.2 §5.9.5: 組織の slug を変更する（リネーム専用・既存 update とは分離）。
     *
     * <p>処理の流れ:</p>
     * <ol>
     *   <li>新 slug が現 slug と同一なら no-op（履歴も書かず現 slug を返す）。</li>
     *   <li>形式・予約語・一意性・他組織履歴予約を検証する（自組織の過去 slug への戻しは許可）。</li>
     *   <li>旧 slug を {@code organization_slug_history} に INSERT → org.slug を新 slug に更新（同一トランザクション）。</li>
     * </ol>
     *
     * <p>認可（ADMIN/DEPUTY 相当）は Controller で {@code AccessControlService.checkAdminOrAbove} が
     * 担保する前提（F00 正準）。本メソッドは認可済み呼び出しを前提とする。</p>
     *
     * @param orgId   対象組織 ID
     * @param newSlug 新しい slug
     * @return 更新後の組織レスポンス（no-op 時も現状を返す）
     * @throws BusinessException 形式不正（ORG_060）/ 予約語（ORG_061）/ 重複（ORG_062）/ 他組織履歴予約（ORG_063）
     */
    @Transactional
    @CacheEvict(value = "org-detail", allEntries = true)
    public ApiResponse<OrganizationResponse> renameSlug(Long orgId, String newSlug) {
        OrganizationEntity org = findOrganizationOrThrow(orgId);
        String oldSlug = org.getSlug();

        // 同一 slug は no-op（200・履歴を増やさない）
        if (oldSlug.equals(newSlug)) {
            int memberCount = (int) userRoleRepository.countByOrganizationId(orgId);
            return ApiResponse.of(toResponse(org, memberCount, null));
        }

        validateRenameSlug(newSlug, orgId);

        // 旧 slug を履歴へ記録（恒久予約＋301 解決元）
        organizationSlugHistoryRepository.save(OrganizationSlugHistoryEntity.builder()
                .organizationId(orgId)
                .oldSlug(oldSlug)
                .build());

        org.renameSlug(newSlug);
        organizationRepository.save(org);

        log.info("組織 slug リネーム完了: orgId={}, {} -> {}", orgId, oldSlug, newSlug);

        int memberCount = (int) userRoleRepository.countByOrganizationId(orgId);
        return ApiResponse.of(toResponse(org, memberCount, null));
    }

    /**
     * リネーム時の新 slug を検証する。作成時の {@link #validateUserSlug(String)} と同方式だが、
     * 履歴予約チェックは「自組織を除外」する（自組織の過去 slug への戻しを許可するため）。
     *
     * @param slug  新 slug
     * @param orgId 自組織 ID（履歴予約判定から除外）
     */
    private void validateRenameSlug(String slug, Long orgId) {
        if (!SlugValidator.isValidFormat(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_060);
        }
        if (SlugValidator.isReserved(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_061);
        }
        // 論理削除済み・PROVISIONED を含めて弾く（永久予約。uq_organizations_slug の一意制約違反で 500 になるのを防ぐ）
        if (organizationRepository.existsBySlugIncludingDeleted(slug)) {
            throw new BusinessException(OrgErrorCode.ORG_062);
        }
        // 他組織の履歴に予約済みなら不可。自組織の過去 slug への戻しは許可（orgId 除外）。
        if (organizationSlugHistoryRepository.existsByOldSlugAndOrganizationIdNot(slug, orgId)) {
            throw new BusinessException(OrgErrorCode.ORG_063);
        }
    }

    /**
     * F01.2 §5.9.5: slug を解決する（旧 slug → 現 slug の 301 判定用・公開 EP から呼ばれる）。
     *
     * <ul>
     *   <li>現 slug で存在 → {@code CURRENT}</li>
     *   <li>無ければ履歴の old_slug 一致を引き、その組織の現 slug へ {@code MOVED(canonicalSlug)}。
     *       ただし対象組織が論理削除済み等で現存しない場合は {@code NOT_FOUND}。</li>
     *   <li>どちらも無ければ {@code NOT_FOUND}</li>
     * </ul>
     *
     * <p>スコープ漏洩対策: 名前等は返さず canonicalSlug のみ。private 組織の実データは
     * {@code getOrganization} の認可が守るため、slug→slug の対応自体は非機密として扱う。</p>
     *
     * @param slug 解決対象 slug
     * @return 解決結果
     */
    public SlugResolveResponse resolveSlug(String slug) {
        if (slug == null || slug.isBlank()) {
            return SlugResolveResponse.notFound();
        }
        if (organizationRepository.existsBySlugAndDeletedAtIsNull(slug)) {
            return SlugResolveResponse.current();
        }
        return organizationSlugHistoryRepository.findByOldSlug(slug)
                .flatMap(history -> organizationRepository.findById(history.getOrganizationId()))
                .map(org -> SlugResolveResponse.moved(org.getSlug()))
                .orElseGet(SlugResolveResponse::notFound);
    }

    /**
     * 組織を更新する（{@code PATCH /organizations/{slug}}）。
     *
     * <p>CMP-261010-1127 E1: 組織行を {@code FOR UPDATE} で取り（ロック後に未アーカイブを確認）、要求の {@code version} を
     * 行の版と照合する。不一致は楽観ロック競合（409 {@code COMMON_003}）で、どの項目も変えない。照合は項目を問わず要求全体に
     * 当てる（お気に入りからの名前の変更を含む）。値が変わる場合だけ版が進み、応答の {@code metadata.version} は flush して
     * 確定した版を返す（応答の版で続けて更新できる。チームの {@code TeamVisibilityTransitionFacade} と同じ作法）。</p>
     *
     * <p>組織行のロックは自己登録の関所（{@code SupporterSelfRegistrationGuard} の組織行の {@code FOR SHARE}）と直列化され、
     * 公開範囲・受け入れの変更と同時に届いた自己登録が変更前の値で成り立つ窓を閉じる。本メソッドは users を取らないので、
     * 関所のロック順（users → 組織行）と循環しない。</p>
     */
    @Transactional
    @CacheEvict(value = "org-detail", allEntries = true)
    public ApiResponse<OrganizationResponse> updateOrganization(Long orgId, UpdateOrganizationRequest req) {
        OrganizationEntity org = organizationRepository.findByIdForUpdate(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
        checkNotArchived(org);
        if (!java.util.Objects.equals(req.getVersion(), org.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(OrganizationEntity.class, orgId);
        }

        // 直接ミューテートで UPDATE を発行する（PR #1643 と同型）。
        // toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化し、
        // slug 一意制約違反で 500 になるため使わない。enum 解決は本層の責務。
        OrganizationEntity.Visibility visibility = req.getVisibility() != null
                ? EnumInputParser.parse(OrganizationEntity.Visibility.class, req.getVisibility(), "visibility")
                : null;
        OrganizationEntity.HierarchyVisibility hierarchyVisibility = req.getHierarchyVisibility() != null
                ? EnumInputParser.parse(OrganizationEntity.HierarchyVisibility.class, req.getHierarchyVisibility(), "hierarchyVisibility")
                : null;
        org.applyUpdate(
                req.getName(),
                req.getNameKana(),
                req.getNickname1(),
                req.getNickname2(),
                req.getPrefecture(),
                req.getCity(),
                visibility,
                hierarchyVisibility,
                req.getSupporterEnabled());
        // flush して楽観ロックの版の加算を確定させ、応答に更新後の版を入れる（値が変わらなければ UPDATE は出ず版も進まない）
        organizationRepository.saveAndFlush(org);

        int memberCount = (int) userRoleRepository.countByOrganizationId(orgId);
        log.info("組織更新完了: orgId={}", orgId);
        return ApiResponse.of(toResponse(org, memberCount, null));
    }

    /**
     * 組織を論理削除する。招待トークンも一括失効。
     *
     * <p>認可（当該組織の ADMIN/DEPUTY 相当）は Controller で
     * {@code AccessControlService.checkAdminOrAbove} が担保する（F00 正準）。
     * 本メソッドは認可済み呼び出しを前提とする。</p>
     */
    @Transactional
    @CacheEvict(value = "org-detail", allEntries = true)
    public void deleteOrganization(Long orgId, Long userId) {
        scopeLifecycleLockService.advanceGeneration(ScopeLifecycleKind.ORGANIZATION, orgId);
        // F01.2.1 §4.5: 閉鎖の世代番号（closure_generation）を組織行のロックの下で進める。申請の作成（チーム行 → 組織行）・
        // 招待のコミット後の読み直し（組織行の共有ロック）と直列化され、削除より前に作られた PENDING は必ず古い世代を持つ
        OrganizationEntity org = organizationRepository.findByIdForUpdate(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
        org.softDelete();
        // role更新は親TXへ持ち込まない。個人招待だけをcommit後にstrict旧世代で片付ける。
        eventPublisher.publishEvent(new PersonalInviteScopeClosedEvent("ORGANIZATION", orgId, org.getClosureGeneration()));

        // F01.2.1 §4.5: チームグループは同じ organization ドメインなので、同じトランザクションで全件を論理削除する
        // （加盟の PENDING・制限の片付けは team ドメインが OrganizationDeletedEvent の AFTER_COMMIT で行う）
        orgTeamGroupRepository.softDeleteAllByOrganizationId(orgId,
                java.time.Instant.now(clock).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));

        // 監査ログ用イベント発行
        eventPublisher.publishEvent(new OrganizationDeletedEvent(userId, orgId));

        log.info("組織削除完了: orgId={}, userId={}", orgId, userId);
    }

    /**
     * 組織をアーカイブする。
     *
     * <p><b>認可は呼び出し元（public 入口）が担保する。本メソッドにガードを置いてはならない。</b>
     * 本メソッドは 2 つの入口から呼ばれ、要求される権限が入口ごとに異なるためである:</p>
     * <ul>
     *   <li>{@code OrganizationController#archiveOrganization} — 当該組織の ADMIN/DEPUTY
     *       （{@code checkAdminOrAbove}）</li>
     *   <li>{@code SystemAdminDashboardController#freezeOrganization} — SYSTEM_ADMIN
     *       （{@code /api/v1/system-admin/**} の SecurityConfig パスルール {@code hasRole("SYSTEM_ADMIN")}）</li>
     * </ul>
     * <p>ここに {@code checkAdminOrAbove} を置くと、対象組織のメンバーではない SYSTEM_ADMIN による
     * 管理コンソールからの凍結が巻き添えで 403 になる。</p>
     */
    @Transactional
    @CacheEvict(value = "org-detail", allEntries = true)
    public void archiveOrganization(Long orgId) {
        // F01.2.1 §6.9: 最初に組織行を PESSIMISTIC_WRITE で取り、ロック取得後に未アーカイブを再確認する。
        // 申請の作成（チーム行 → 組織行）・招待のコミット後の読み直し（組織行の共有ロック）と直列化される
        OrganizationEntity org = organizationRepository.findByIdForUpdate(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
        if (org.getArchivedAt() != null) {
            throw new BusinessException(OrgErrorCode.ORG_003);
        }
        org.archive();
        eventPublisher.publishEvent(new PersonalInviteScopeClosedEvent("ORGANIZATION", orgId, org.getClosureGeneration()));
        // 当該組織の PENDING（申請・招待）の片付けは team ドメインが AFTER_COMMIT で行う（§4.5。ACTIVE は残す）
        eventPublisher.publishEvent(new OrganizationArchivedEvent(null, orgId));
        log.info("組織アーカイブ完了: orgId={}", orgId);
    }

    /**
     * 組織のアーカイブを解除する。
     *
     * <p><b>認可は呼び出し元（public 入口）が担保する。</b>理由は
     * {@link #archiveOrganization(Long)} と同じ（組織 ADMIN 経路と SYSTEM_ADMIN 経路の 2 入口を持つ）。</p>
     */
    @Transactional
    @CacheEvict(value = "org-detail", allEntries = true)
    public void unarchiveOrganization(Long orgId) {
        OrganizationEntity org = findOrganizationOrThrow(orgId);
        org.unarchive();
        // F01.2.1 §4.5: 閉鎖の片付けがまだ済んでいなくても、閉鎖より前の PENDING は解除で復元しない。片付けは team ドメインが
        // AFTER_COMMIT で行う（閉鎖の世代番号 closure_generation が記録より進んだ行＝閉鎖より前に作られた行だけを消す。
        // 解除後の申請・招待はいまの世代を記録しているので触れない）
        eventPublisher.publishEvent(new OrganizationReopenedEvent(orgId));
        log.info("組織アーカイブ解除完了: orgId={}", orgId);
    }

    /**
     * 組織をキーワード検索する。
     *
     * <p>認可根治 Wave6: {@code OrganizationRepository#searchByKeyword} が
     * <b>PUBLIC かつ未アーカイブ</b>に絞り込む。本メソッド側では追加の絞り込みを行わない。</p>
     */
    public PagedResponse<OrganizationSummaryResponse> searchOrganizations(String keyword, Pageable pageable) {
        Page<OrganizationEntity> page = organizationRepository.searchByKeyword(
                keyword != null ? keyword : "", pageable);

        var orgIds = page.getContent().stream().map(OrganizationEntity::getId).toList();
        var memberCounts = orgIds.isEmpty() ? Map.<Long, Long>of()
                : ScopeMemberCountSql.toCountMap(organizationRepository.countLiveMembersByScopeIds(orgIds));
        var data = page.getContent().stream()
                .map(org -> {
                    int memberCount = memberCounts.getOrDefault(org.getId(), 0L).intValue();
                    return new OrganizationSummaryResponse(
                            org.getSlug(), org.getSlug(), org.getName(), org.getOrgType().name(),
                            org.getVisibility().name(), memberCount);
                })
                .toList();

        var meta = new PagedResponse.PageMeta(
                page.getTotalElements(), page.getNumber(), page.getSize(), page.getTotalPages());
        return PagedResponse.of(data, meta);
    }

    /**
     * 組織のメンバー一覧を取得する。
     *
     * <p>{@link OrganizationMembershipService#getMembers(Long, Pageable)} へ委譲。</p>
     */
    public PagedResponse<MemberResponse> getMembers(Long orgId, Pageable pageable) {
        return organizationMembershipService.getMembers(orgId, pageable);
    }

    // ========================================
    // フォロー（SUPPORTER）
    // ========================================

    /**
     * 組織のフォローを解除する。
     *
     * <p>{@link OrganizationMembershipService#unfollowOrganization(Long, Long)} へ委譲。</p>
     */
    public void unfollowOrganization(Long userId, Long orgId) {
        organizationMembershipService.unfollowOrganization(userId, orgId);
    }

    /**
     * 組織に所属するチーム一覧を取得する（team_org_memberships.status = ACTIVE）。
     *
     * <p>{@link OrganizationMembershipService#getTeams(Long)} へ委譲。</p>
     */
    public List<OrgTeamMembershipView> getTeams(Long orgId) {
        return organizationMembershipService.getTeams(orgId);
    }

    /**
     * 組織配下の全メンバーを取得する。
     * scope: ORGANIZATION=直属のみ / TEAM=チームメンバーのみ / INDIVIDUAL=全員
     *
     * <p>{@link OrganizationMembershipService#getAllMembers(Long, String)} へ委譲。</p>
     */
    public List<OrgAllMembersResponse> getAllMembers(Long orgId, String scope) {
        return organizationMembershipService.getAllMembers(orgId, scope);
    }

    // ========================================
    // F01.2 階層表示API
    // ========================================

    /**
     * 対象組織の祖先チェーン（root → 直近の親 の順）を返す。
     *
     * <p>{@link OrganizationHierarchyService#getAncestors(Long, Long)} へ委譲。</p>
     */
    public AncestorsResponse getAncestors(Long orgId, Long requesterId) {
        return organizationHierarchyService.getAncestors(orgId, requesterId);
    }

    /**
     * 対象組織の直近の子組織一覧を返す。
     *
     * <p>{@link OrganizationHierarchyService#getChildren(Long, Long, String, int)} へ委譲。</p>
     */
    public ChildrenResponse getChildren(Long orgId, Long requesterId, String cursor, int size) {
        return organizationHierarchyService.getChildren(orgId, requesterId, cursor, size);
    }

    // ========================================
    // ドメイン間 slug 解決（Todoドメイン等から利用）
    // ========================================

    /**
     * 指定 ID 集合に対して id → slug のマッピングを一括取得する（N+1 回避）。
     *
     * <p>TodoResponseConverter 等の他ドメインが organization Entity を直接参照することを防ぐために
     * プリミティブ（Map&lt;Long, String&gt;）のみを返す。Entity は漏らさない。</p>
     *
     * @param ids 取得対象の組織 ID 集合
     * @return id → slug の Map（論理削除済みは除外）。ids が空の場合は空 Map を返す
     */
    public Map<Long, String> getSlugsByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return organizationRepository.findSlugMapByIdIn(ids);
    }

    /**
     * 指定 ID のうち、個別の入口（{@link #resolveOrgId}）から開ける組織だけを 1 SQL で返す（CMP-261230-1946）。
     *
     * <p>在籍の行は組織の削除後・承認前にも残るため、在籍から集めた ID を検索条件にする前に絞る。アーカイブ済みは
     * 個別の入口と同じく含める。空の入力では SQL を発行しない。</p>
     */
    public Set<Long> filterOpenIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(organizationRepository.findOpenIdsByIdIn(ids));
    }

    /**
     * 指定 ID 集合に対して id → name（組織名）のマッピングを一括取得する（N+1 回避）。
     *
     * <p>マイページ 組織プロジェクト集約で {@code ProjectService} が組織名を付与する際に使用する。
     * プリミティブ（Map&lt;Long, String&gt;）のみを返し、Entity は漏らさない。
     * {@link #getSlugsByIds(Collection)} と対をなす。</p>
     *
     * @param ids 取得対象の組織 ID 集合
     * @return id → name の Map（論理削除済みは除外）。ids が空の場合は空 Map を返す
     */
    public Map<Long, String> getNamesByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return organizationRepository.findNameMapByIdIn(ids);
    }

    /**
     * 単一組織 ID から slug を取得する。
     *
     * <p>論理削除済み・存在しない場合は {@code null} を返す（例外を投げない）。</p>
     *
     * @param id 組織 ID
     * @return slug 文字列。存在しない場合は null
     */
    public String getSlugById(Long id) {
        if (id == null) {
            return null;
        }
        return organizationRepository.findById(id).map(o -> o.getSlug()).orElse(null);
    }

    /** 新しい購入を受け付ける組織を副作用の前に確認する。 */
    public Optional<String> findActiveSlugById(Long id) {
        return activeSlug(organizationRepository.findById(id));
    }

    private static Optional<String> activeSlug(Optional<OrganizationEntity> organization) {
        return organization.filter(org -> org.getLifecycleStatus() == OrganizationEntity.LifecycleStatus.ACTIVE
                        && org.getArchivedAt() == null && org.getDeletedAt() == null)
                .map(OrganizationEntity::getSlug);
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private OrganizationEntity findOrganizationOrThrow(Long orgId) {
        return organizationRepository.findById(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }

    /**
     * slug で組織を取得する。存在しない場合は 404 例外を投げる（IDOR 対策）。
     *
     * @param slug URL 識別子（カスタムスラッグ）
     * @return 組織エンティティ
     */
    private OrganizationEntity findOrganizationBySlugOrThrow(String slug) {
        // 柱②-3 検分 P1-2 根治: PROVISIONED（承諾前の事前作成状態）を除外するため
        // ACTIVE 限定クエリへ差し替える。getOrganization/resolveOrgId は多数の API の入口であり、
        // 承諾前スコープを認可判定より前に解決できてはならない。
        return organizationRepository.findBySlugAndDeletedAtIsNullAndLifecycleStatus(
                        slug, OrganizationEntity.LifecycleStatus.ACTIVE)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }

    private void checkNotArchived(OrganizationEntity org) {
        if (org.getArchivedAt() != null) {
            throw new BusinessException(OrgErrorCode.ORG_003);
        }
    }

    /**
     * 組織詳細レスポンスを組み立てる。
     *
     * <p>CMP-261004-1942: {@code social}（サポーター数）は membership ドメインの集計であり、本 Service の
     * トランザクションから membership の Repository へ届かせない（D-3T・原則 5）。作成直後の 0 以外は
     * {@code null} で組み立て、トランザクションの外の {@link OrganizationDetailFacade} が合成する。
     * そのため {@code org-detail} キャッシュには人数を載せない。</p>
     */
    private OrganizationResponse toResponse(
            OrganizationEntity org, int memberCount, OrganizationResponse.OrgSocialDto social) {
        return OrganizationResponse.builder()
                .id(org.getSlug())
                .slug(org.getSlug())
                .numericId(org.getId())
                .basicInfo(new OrganizationResponse.OrgBasicInfoDto(
                        org.getName(), org.getNameKana(),
                        org.getNickname1(), org.getNickname2()))
                .hierarchy(new OrganizationResponse.OrgHierarchyDto(
                        org.getOrgType() != null ? org.getOrgType().name() : null,
                        org.getParentOrganizationId()))
                .location(new OrganizationResponse.OrgLocationDto(
                        org.getPrefecture(), org.getCity()))
                .visibility(new OrganizationResponse.OrgVisibilityDto(
                        org.getVisibility() != null ? org.getVisibility().name() : null,
                        org.getHierarchyVisibility() != null ? org.getHierarchyVisibility().name() : null,
                        org.getSupporterEnabled()))
                .metadata(new OrganizationResponse.OrgMetadataDto(
                        org.getVersion(), memberCount,
                        // 画像 URL 根治 Phase 2: 生 R2 キーを署名付き表示 URL（絶対 URL）へ解決して返す。
                        mediaUrlResolver.resolve(org.getIconUrl()),
                        mediaUrlResolver.resolve(org.getBannerUrl())))
                .timestamps(new OrganizationResponse.OrgTimestampsDto(
                        org.getArchivedAt(), org.getCreatedAt()))
                .teamApplication(new OrganizationResponse.TeamApplicationDto(
                        Boolean.TRUE.equals(org.getTeamApplicationEnabled())))
                .social(social)
                .build();
    }
}
