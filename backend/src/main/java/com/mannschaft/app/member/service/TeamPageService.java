package com.mannschaft.app.member.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.MemberSubtabKey;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.PageType;
import com.mannschaft.app.member.PageVisibility;
import com.mannschaft.app.member.dto.CreateTeamPageRequest;
import com.mannschaft.app.member.dto.PreviewTokenResponse;
import com.mannschaft.app.member.dto.PublishRequest;
import com.mannschaft.app.member.dto.SectionResponse;
import com.mannschaft.app.member.dto.MemberProfileResponse;
import com.mannschaft.app.member.dto.TeamPageResponse;
import com.mannschaft.app.member.dto.UpdateTeamPageRequest;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.entity.TeamPageSectionEntity;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.member.repository.TeamPageSectionRepository;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import com.mannschaft.app.common.token.PlaintextTokenDebt;

/**
 * メンバー紹介ページサービス。ページのCRUD・公開管理・プレビュートークンを担当する。
 *
 * <p><b>TX 境界（PR #3387 D-3T 根治）</b>: クラス単位の {@code @Transactional} を付けない。閲覧系メソッドは
 * 他ドメインの権限確認（{@code AccessControlService}）を読むので、member の TX の外で走らせる
 * （付けると権限確認が member の TX に入り、D-3T が赤になる）。既存ページへの書き込みも TX 外で認可し、
 * 保存は {@link MemberPageWriter} の単一 TX に渡す（{@code createPage} だけはメソッド単位の TX）。閲覧で生じる短い隙の扱いは
 * docs/features/F06.6_member_subtab_visibility.md「TX 境界とレース」節を参照。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamPageService {

    private final TeamPageRepository pageRepository;
    private final TeamPageSectionRepository sectionRepository;
    private final MemberProfileRepository profileRepository;
    private final MemberMapper memberMapper;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final MemberSubtabVisibilityService memberSubtabVisibilityService;
    private final TeamPageSelfEditWriter selfEditWriter;
    private final MemberPageWriter pageWriter;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String SCOPE_TEAM = "TEAM";
    private static final String SCOPE_ORGANIZATION = "ORGANIZATION";

    /**
     * ページ一覧をページング取得する。teamId/organizationId は呼び出し元が明示的に指定するスコープの
     * ため、非所属者は 403（COMMON_002）で拒否する（Wave3-B2 member 認可根治）。
     *
     * <p>CMP-260919-1140 Phase 1: 組織スコープは「紹介」サブタブの外側の門
     * （{@link MemberSubtabVisibilityService#assertViewable}）で判定する。既定値（MEMBER）は
     * 従来の {@code checkMembership} と等価。チームスコープは Phase 1 対象外のため従来どおり
     * {@code checkMembership} を維持する。組織の年度下書きは対象組織の ADMIN と実効
     * MANAGE_CONTENT を持つ副管理者だけに一覧表示する。</p>
     *
     * <p>検分修正（P1）: サブタブが PUBLIC 設定でも、それは「サブタブという入口」の可視性に過ぎず、
     * ページ個別の {@code visibility}（{@link PageVisibility#MEMBERS_ONLY}）までは緩めない（AND 条件。
     * 設計書 F06.2 §アクセス制御ロジック 1081-1082 行）。非会員（サブタブ門は通過したがスコープの
     * メンバーではない）には {@code MEMBERS_ONLY} ページを列挙させない。</p>
     */
    public Page<TeamPageResponse> listPages(Long actorUserId, Long teamId, Long organizationId, Pageable pageable) {
        boolean isAdmin;
        boolean isMember = false;
        if (teamId != null) {
            scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TEAM);
            isAdmin = accessControlService.isAdminOrAbove(actorUserId, teamId, SCOPE_TEAM);
        } else {
            memberSubtabVisibilityService.assertViewable(
                    actorUserId, ScopeType.ORGANIZATION, organizationId, MemberSubtabKey.MEMBER_PROFILES);
            // 検分修正（3巡目・P2）: assertViewable の外側の門は SYSTEM_ADMIN を無条件バイパスする
            // （設計書 F06.6 §9.1）。一覧の内側の判定も揃え、所属のない SYSTEM_ADMIN を ADMIN 同様に
            // 従来の管理者経路へ通す（isAdminOrAbove だけだと SYSTEM_ADMIN は非会員扱いになり、
            // 外側の門のバイパスと矛盾して公開済みのみに縮退していた）。
            isAdmin = accessControlService.isSystemAdmin(actorUserId)
                    || accessControlService.isAdminOrAbove(actorUserId, organizationId, SCOPE_ORGANIZATION);
            if (!isAdmin) {
                // 検分指摘A（P1）: isMember() は所属の有無（SUPPORTER も true）を見るだけで、
                // F06.2 の「MEMBERS_ONLY = MEMBER 以上」という仕様のロール閾値と一致しない。
                // hasRoleOrAbove(...,"MEMBER") で SUPPORTER を除外する。
                isMember = accessControlService.hasRoleOrAbove(
                        actorUserId, organizationId, SCOPE_ORGANIZATION, "MEMBER");
            }
        }
        Page<TeamPageEntity> page;
        if (teamId != null) {
            page = pageRepository.findByTeamIdOrderBySortOrder(teamId, pageable);
        } else if (isAdmin) {
            page = canViewOrganizationYearlyDraft(actorUserId, organizationId)
                    ? pageRepository.findByOrganizationIdOrderBySortOrder(organizationId, pageable)
                    : pageRepository.findOrganizationPagesExcludingTypeAndStatus(
                            organizationId, PageType.YEARLY, PageStatus.DRAFT, pageable);
        } else if (isMember) {
            // 内側の扉: DRAFT ページは非管理者の一覧から除外（組織スコープのみ・Phase 1）
            page = pageRepository.findByOrganizationIdAndStatusOrderBySortOrder(
                    organizationId, PageStatus.PUBLISHED, pageable);
        } else {
            // 非会員（サブタブ門は通過したがスコープ非所属）: ページ個別 visibility=PUBLIC のみ列挙可
            page = pageRepository.findByOrganizationIdAndStatusAndVisibilityOrderBySortOrder(
                    organizationId, PageStatus.PUBLISHED, PageVisibility.PUBLIC, pageable);
        }
        return page.map(memberMapper::toTeamPageResponse);
    }

    /**
     * ページ詳細をセクション・メンバー付きで取得する。
     *
     * <p>URL に teamId/organizationId を含まない bare id エンドポイントのため、entity 由来スコープで
     * 認可判定し、非所属者には 404（PAGE_NOT_FOUND）で存在秘匿する（Wave3-B2 member BOLA対策）。</p>
     */
    public TeamPageResponse getPage(Long actorUserId, Long pageId) {
        TeamPageEntity entity = findPageOrThrow(pageId);
        checkPageViewableOrNotFound(actorUserId, entity);
        List<TeamPageSectionEntity> sections = sectionRepository.findByTeamPageIdOrderBySortOrder(pageId);
        List<MemberProfileEntity> members = profileRepository.findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(pageId);

        List<SectionResponse> sectionResponses = memberMapper.toSectionResponseList(sections);
        List<MemberProfileResponse> memberResponses = memberMapper.toMemberProfileResponseList(members);

        return memberMapper.toTeamPageDetailResponse(entity, sectionResponses, memberResponses);
    }

    /**
     * ページを作成する。
     */
    @Transactional
    public TeamPageResponse createPage(Long userId, CreateTeamPageRequest request) {
        PageType pageType = EnumInputParser.parse(PageType.class, request.getPageType(), "pageType");
        Long teamId = request.getTeamId();
        Long organizationId = request.getOrganizationId();

        // Wave3-B2 member 認可根治: 作成先スコープは呼び出し元が明示的に指定するため checkAdminOrAbove（403）
        if (teamId != null) {
            accessControlService.checkAdminOrAbove(userId, teamId, SCOPE_TEAM);
        } else {
            accessControlService.checkAdminOrAbove(userId, organizationId, SCOPE_ORGANIZATION);
        }

        // メインページの重複チェック
        if (pageType == PageType.MAIN) {
            if (teamId != null && pageRepository.findByTeamIdAndPageType(teamId, PageType.MAIN).isPresent()) {
                throw new BusinessException(MemberErrorCode.DUPLICATE_MAIN_PAGE);
            }
            if (organizationId != null && pageRepository.findByOrganizationIdAndPageType(organizationId, PageType.MAIN).isPresent()) {
                throw new BusinessException(MemberErrorCode.DUPLICATE_MAIN_PAGE);
            }
        }

        // 年度重複チェック
        if (pageType == PageType.YEARLY && request.getYear() != null) {
            if (teamId != null && pageRepository.existsByTeamIdAndYear(teamId, request.getYear())) {
                throw new BusinessException(MemberErrorCode.DUPLICATE_YEAR);
            }
            if (organizationId != null && pageRepository.existsByOrganizationIdAndYear(organizationId, request.getYear())) {
                throw new BusinessException(MemberErrorCode.DUPLICATE_YEAR);
            }
        }

        // スラッグ重複チェック
        if (teamId != null && pageRepository.existsByTeamIdAndSlug(teamId, request.getSlug())) {
            throw new BusinessException(MemberErrorCode.DUPLICATE_SLUG);
        }
        if (organizationId != null && pageRepository.existsByOrganizationIdAndSlug(organizationId, request.getSlug())) {
            throw new BusinessException(MemberErrorCode.DUPLICATE_SLUG);
        }

        PageVisibility visibility = request.getVisibility() != null
                ? EnumInputParser.parse(PageVisibility.class, request.getVisibility(), "visibility") : PageVisibility.MEMBERS_ONLY;

        TeamPageEntity entity = TeamPageEntity.builder()
                .teamId(teamId)
                .organizationId(organizationId)
                .title(request.getTitle())
                .slug(request.getSlug())
                .pageType(pageType)
                .year(request.getYear())
                .description(request.getDescription())
                .coverImageS3Key(request.getCoverImageS3Key())
                .visibility(visibility)
                .createdBy(userId)
                .build();

        TeamPageEntity saved = pageRepository.save(entity);
        log.info("ページ作成: id={}, pageType={}", saved.getId(), pageType);
        return memberMapper.toTeamPageResponse(saved);
    }

    /**
     * ページを更新する。
     */
    public TeamPageResponse updatePage(Long actorUserId, Long pageId, UpdateTeamPageRequest request) {
        TeamPageEntity current = findPageOrThrow(pageId);
        boolean draftAllowed = checkPageAdminOrNotFound(actorUserId, current);

        // 旧 PUT からも、チーム管理者以外は許可の値を変えられない。
        boolean changesSelfEdit = changesSelfEdit(current, request);
        if (changesSelfEdit) {
            checkTeamSelfEditSettingAdmin(actorUserId, current);
        }

        return pageWriter.write(pageId, draftAllowed, entity -> {
            // 認可の後に許可の値が変わっていた場合、管理者確認を経ていない書き戻しは通さない。
            if (!changesSelfEdit && changesSelfEdit(entity, request)) {
                throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
            }
            PageVisibility visibility = request.getVisibility() != null
                    ? EnumInputParser.parse(PageVisibility.class, request.getVisibility(), "visibility")
                    : entity.getVisibility();
            Boolean allowSelfEdit = request.getAllowSelfEdit() != null
                    ? request.getAllowSelfEdit() : entity.getAllowSelfEdit();
            Integer sortOrder = request.getSortOrder() != null
                    ? request.getSortOrder() : entity.getSortOrder();

            entity.update(request.getTitle(), request.getSlug(), request.getDescription(),
                    request.getCoverImageS3Key(), visibility, allowSelfEdit, sortOrder);

            TeamPageEntity saved = pageRepository.save(entity);
            log.info("ページ更新: id={}", pageId);
            return memberMapper.toTeamPageResponse(saved);
        });
    }

    private boolean changesSelfEdit(TeamPageEntity page, UpdateTeamPageRequest request) {
        return page.getTeamId() != null && request.getAllowSelfEdit() != null
                && !request.getAllowSelfEdit().equals(page.getAllowSelfEdit());
    }

    /** 指定チームの管理者だけがページの本人編集許可を変更できる。 */
    public TeamPageResponse updateSelfEdit(Long actorUserId, Long pageId, boolean allowed) {
        TeamPageEntity page = findPageOrThrow(pageId);
        checkTeamSelfEditSettingAdmin(actorUserId, page);
        return memberMapper.toTeamPageResponse(selfEditWriter.update(pageId, allowed));
    }

    private void checkTeamSelfEditSettingAdmin(Long actorUserId, TeamPageEntity page) {
        if (page.getTeamId() == null || !accessControlService.isAdmin(actorUserId, page.getTeamId(), SCOPE_TEAM)) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
    }

    /**
     * ページを論理削除する。
     */
    public void deletePage(Long actorUserId, Long pageId) {
        boolean draftAllowed = checkPageAdminOrNotFound(actorUserId, findPageOrThrow(pageId));
        pageWriter.write(pageId, draftAllowed, entity -> {
            entity.softDelete();
            pageRepository.save(entity);
            log.info("ページ削除: id={}", pageId);
            return null;
        });
    }

    /**
     * 公開ステータスを変更する。
     */
    public TeamPageResponse changeStatus(Long actorUserId, Long pageId, PublishRequest request) {
        boolean draftAllowed = checkPageAdminOrNotFound(actorUserId, findPageOrThrow(pageId));
        PageStatus status = EnumInputParser.parse(PageStatus.class, request.getStatus(), "status");
        return pageWriter.write(pageId, draftAllowed, entity -> {
            entity.changeStatus(status);
            TeamPageEntity saved = pageRepository.save(entity);
            log.info("ページステータス変更: id={}, status={}", pageId, status);
            return memberMapper.toTeamPageResponse(saved);
        });
    }

    /**
     * プレビュートークンを発行する。
     */
    @PlaintextTokenDebt(cmp = "CMP-261125-0945")
    public PreviewTokenResponse issuePreviewToken(Long actorUserId, Long pageId) {
        boolean draftAllowed = checkPageAdminOrNotFound(actorUserId, findPageOrThrow(pageId));

        byte[] tokenBytes = new byte[48];
        SECURE_RANDOM.nextBytes(tokenBytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
        LocalDateTime expiresAt = LocalDateTime.now().plusHours(24);

        return pageWriter.write(pageId, draftAllowed, entity -> {
            entity.setPreviewToken(token, expiresAt);
            pageRepository.save(entity);

            String previewUrl = String.format("/team/pages/%s?preview_token=%s", entity.getSlug(), token);
            log.info("プレビュートークン発行: pageId={}", pageId);

            return new PreviewTokenResponse(entity.getId(), token, previewUrl, expiresAt);
        });
    }

    /**
     * プレビュートークンを無効化する。
     */
    public void revokePreviewToken(Long actorUserId, Long pageId) {
        boolean draftAllowed = checkPageAdminOrNotFound(actorUserId, findPageOrThrow(pageId));
        pageWriter.write(pageId, draftAllowed, entity -> {
            entity.clearPreviewToken();
            pageRepository.save(entity);
            log.info("プレビュートークン無効化: pageId={}", pageId);
            return null;
        });
    }

    /**
     * ページエンティティを取得する。存在しない場合は例外をスローする。
     */
    TeamPageEntity findPageOrThrow(Long pageId) {
        return pageRepository.findById(pageId)
                .orElseThrow(() -> new BusinessException(MemberErrorCode.PAGE_NOT_FOUND));
    }

    /**
     * ページ entity 由来スコープでメンバー（または ADMIN 以上）であることを検証する（base 同一の会員確認）。
     *
     * <p><b>操作系・業務用の読み出し専用。公開閲覧の緩和（「紹介」サブタブの min_role・SYSTEM_ADMIN
     * バイパス等）を入れてはならない。</b>閲覧経路（getPage・listSections・listProfiles・getProfile）は
     * {@link #checkPageViewableOrNotFound}、MEMBER 以上を要する操作経路（lookupMembers・copyMembers の
     * コピー元）は {@link #checkPageMemberRoleOrNotFound} を使う（PR #3387 判定分離）。</p>
     *
     * <p>URL に teamId/organizationId を含まない bare id エンドポイント向け。checkMembership の
     * ような 403（COMMON_002）ではなく、非所属者には 404（PAGE_NOT_FOUND）で存在秘匿する
     * （Wave3-B2 member BOLA対策。workflow ドメイン {@code WorkflowApprovalService#decide} 踏襲）。</p>
     */
    void checkPageMembershipOrNotFound(Long actorUserId, TeamPageEntity page) {
        Long scopeId = resolveScopeId(page);
        String scopeType = resolveScopeType(page);
        // 非公開チームでは、会員でも管理者（user_roles のみ・在籍なしを含む）でも親チーム上限を越えれば見せない（CMP-261124-0159）
        if (!scopeContentAccessGate.canAccessScopeContent(actorUserId, scopeId, scopeType)
                && !(accessControlService.isAdminOrAbove(actorUserId, scopeId, scopeType)
                && !scopeContentAccessGate.isBeyondTeamContentCap(actorUserId, scopeId, scopeType))) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
    }

    /**
     * 閲覧経路（getPage・listSections・listProfiles・getProfile）の判定。見られない場合は 404
     * （PAGE_NOT_FOUND）で存在秘匿する。
     *
     * <p>CMP-260919-1140 Phase 1: 組織スコープは「紹介」サブタブの外側の門（min_role）と、ページ個別の
     * 内側の扉（DRAFT 秘匿・MEMBERS_ONLY）の AND で判定する。サブタブの公開設定による緩和は閲覧だけに
     * 効かせるため、操作系の判定（{@link #checkPageMembershipOrNotFound}・
     * {@link #checkPageMemberRoleOrNotFound}）とは分けている（PR #3387 判定分離）。
     * チームスコープは Phase 1 対象外のため従来どおりの会員確認を維持する。</p>
     */
    void checkPageViewableOrNotFound(Long actorUserId, TeamPageEntity page) {
        Long scopeId = resolveScopeId(page);
        String scopeType = resolveScopeType(page);

        // 組織の年度下書きは通常閲覧の管理者バイパスより先に対象組織の実効権限を確認する。
        if (page.isOrganizationYearlyDraft()) {
            if (!canViewOrganizationYearlyDraft(actorUserId, scopeId)) {
                throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
            }
            return;
        }

        // 上記の年度下書きを除き、ADMIN/DEPUTY_ADMIN 以上は全ページ閲覧可
        // 非公開チームでは管理者の高速パスにも親チーム上限を AND する（在籍を失ってロールだけ残った元管理者を通さない。
        // CMP-261124-0159）。上限を越える者は下の会員確認（canAccessScopeContent）で 404 になる。
        if (accessControlService.isAdminOrAbove(actorUserId, scopeId, scopeType)
                && !scopeContentAccessGate.isBeyondTeamContentCap(actorUserId, scopeId, scopeType)) {
            return;
        }

        // CMP-260919-1140 Phase 1: 組織スコープは「紹介」サブタブの外側の門（min_role）で判定する。
        // 既定値（MEMBER）は従来の isMember 判定と等価。両方（外側の門＋内側の扉）を通った人だけ見える。
        // チームスコープは Phase 1 対象外のため従来どおり isMember のみを維持する（下書き判定も対象外。
        // DRAFT ブロックを全スコープに広げると Wave3-B2 の既存 TEAM スコープ挙動を壊すため、
        // 内側の扉（DRAFT 非表示）は組織スコープ限定で適用する）。
        if (SCOPE_ORGANIZATION.equals(scopeType)) {
            // 検分修正（3巡目・P2）: assertViewable の外側の門は SYSTEM_ADMIN を無条件バイパスする
            // （設計書 F06.6 §9.1 に明記）。内側の判定（DRAFT 秘匿・visibility 判定）が
            // isAdminOrAbove/hasRoleOrAbove のみに基づくと、所属のない SYSTEM_ADMIN がここで
            // 弾かれ、外側の門のバイパスと矛盾する（一覧は公開済みのみ・詳細は DRAFT が 404 になる）。
            // SYSTEM_ADMIN は ADMIN と同様に全ページ閲覧可とする。
            if (accessControlService.isSystemAdmin(actorUserId)) {
                return;
            }
            // 内側の扉: 下書き（DRAFT）ページは ADMIN 以外の誰にも見せない（設計書 §5 合成ルール）
            if (page.getStatus() == PageStatus.DRAFT) {
                throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
            }
            try {
                memberSubtabVisibilityService.assertViewable(
                        actorUserId, ScopeType.ORGANIZATION, scopeId, MemberSubtabKey.MEMBER_PROFILES);
            } catch (BusinessException ex) {
                // Wave3-B2 member BOLA対策の 404 秘匿パターンを維持（403 ではなく 404 を返す）
                throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
            }
            // 検分修正（P1）: サブタブの外側の門（min_role）は「サブタブという入口」の可視性であり、
            // ページ個別の visibility（MEMBERS_ONLY）までは緩めない（AND 条件。設計書 F06.2
            // §アクセス制御ロジック 1081-1082 行）。サブタブが PUBLIC 設定でも、ページが
            // MEMBERS_ONLY なら非会員は拒否する。
            //
            // 検分指摘A（2巡目・P1）: 判定は isMember()（所属の有無。SUPPORTER も true）ではなく
            // ロール閾値（MEMBER 以上）で行う。isMember() のままだと SUPPORTER も MEMBERS_ONLY を
            // 閲覧できてしまい、F06.2 の「MEMBERS_ONLY = MEMBER 以上」仕様に反する。
            if (page.getVisibility() == PageVisibility.MEMBERS_ONLY
                    && !accessControlService.hasRoleOrAbove(actorUserId, scopeId, scopeType, "MEMBER")) {
                throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
            }
            return;
        }

        if (!scopeContentAccessGate.canAccessScopeContent(actorUserId, scopeId, scopeType)) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
    }

    private boolean canViewOrganizationYearlyDraft(Long actorUserId, Long organizationId) {
        return accessControlService.isAdmin(actorUserId, organizationId, SCOPE_ORGANIZATION)
                || (accessControlService.isAdminOrAbove(actorUserId, organizationId, SCOPE_ORGANIZATION)
                && accessControlService.hasPermission(
                        actorUserId, organizationId, SCOPE_ORGANIZATION, "MANAGE_CONTENT"));
    }

    /**
     * このページが組織の年度下書きである場合にも扱えるかを返す。組織の年度紹介以外は常に true。
     * 閲覧（{@link #checkPageViewableOrNotFound}）と同じ実効権限で判定する。
     */
    private boolean canHandleIfDraft(Long actorUserId, TeamPageEntity page) {
        return page.getTeamId() != null || page.getPageType() != PageType.YEARLY
                || canViewOrganizationYearlyDraft(actorUserId, page.getOrganizationId());
    }

    /**
     * 操作経路（lookupMembers・copyMembers のコピー元）の判定。スコープで MEMBER 以上でなければ 404
     * （PAGE_NOT_FOUND）で存在秘匿する。
     *
     * <p>サブタブの公開設定による緩和は効かせない（SUPPORTER・非会員は公開ページでも拒否する）。
     * 会員の番号・氏名を引き当てる検索や、他ページへの複製は業務操作であり、閲覧の緩和と
     * 同じ門で通してはならない（PR #3387 判定分離）。</p>
     *
     * <p>組織の年度下書きは、閲覧できない者には検索もコピー元指定もさせない。</p>
     *
     * @return 組織の年度下書きも扱えるか（書き込み直前の状態確認に使う）
     */
    boolean checkPageMemberRoleOrNotFound(Long actorUserId, TeamPageEntity page) {
        if (!accessControlService.hasRoleOrAbove(
                actorUserId, resolveScopeId(page), resolveScopeType(page), "MEMBER")
                // 従来 hasRoleOrAbove が許可していた SYSTEM_ADMIN には上限を足さない（F00 §20.2 規則 6）
                || (!scopeContentAccessGate.isSystemAdmin(actorUserId)
                && scopeContentAccessGate.isBeyondTeamContentCap(
                        actorUserId, resolveScopeId(page), resolveScopeType(page)))) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        boolean draftAllowed = canHandleIfDraft(actorUserId, page);
        if (!draftAllowed && page.isOrganizationYearlyDraft()) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        return draftAllowed;
    }

    /**
     * ページ entity 由来スコープでアクターが ADMIN/DEPUTY_ADMIN 以上かどうかを判定する（真偽値のみ・例外なし）。
     *
     * <p>検分修正（3巡目・P1）: {@link MemberProfileService#listProfiles}/{@code getProfile} から、
     * 非表示（{@code is_visible = false}）プロフィールの除外要否を切り替えるために公開する。
     * 管理者は編集用途のため非表示行も含めて閲覧できる必要があり、それ以外（会員・非会員問わず）は
     * 非表示行を除外する。</p>
     *
     * <p>検分修正（4巡目・P2）: {@code isAdminOrAbove} は SYSTEM_ADMIN を含まない（ADMIN_ROLES =
     * {@code {"ADMIN","DEPUTY_ADMIN"}}）。{@link #checkPageViewableOrNotFound} は組織スコープで
     * SYSTEM_ADMIN を無条件バイパスするのに、本メソッドがバイパスしないと、所属のない SYSTEM_ADMIN は
     * 一覧で非表示行が欠け、非表示プロフィールの詳細取得が 404 になる（前段の到達判定と矛盾する）。
     * 同一 PR で新設した SYSTEM_ADMIN バイパス（{@link #listPages}・{@link #checkPageViewableOrNotFound}）
     * と扱いを揃える。</p>
     */
    boolean isPageAdmin(Long actorUserId, TeamPageEntity page) {
        return accessControlService.isSystemAdmin(actorUserId)
                || accessControlService.isAdminOrAbove(actorUserId, resolveScopeId(page), resolveScopeType(page));
    }

    /**
     * ページ entity 由来スコープで ADMIN/DEPUTY_ADMIN 以上であることを検証する（変更系）。
     * 非所属者には 404（PAGE_NOT_FOUND）で存在秘匿する（Wave3-B2 member BOLA対策）。
     *
     * <p>組織の年度下書きへの書き込みは、閲覧と同じく対象組織の ADMIN か実効 {@code MANAGE_CONTENT} を持つ
     * 副管理者に限り、資格がなければ同じ 404 とする。</p>
     *
     * @return 組織の年度下書きも扱えるか（書き込み直前の状態確認に使う）
     */
    boolean checkPageAdminOrNotFound(Long actorUserId, TeamPageEntity page) {
        Long scopeId = resolveScopeId(page);
        String scopeType = resolveScopeType(page);
        if (!accessControlService.isAdminOrAbove(actorUserId, scopeId, scopeType)) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        boolean draftAllowed = canHandleIfDraft(actorUserId, page);
        if (!draftAllowed && page.isOrganizationYearlyDraft()) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        return draftAllowed;
    }

    /** 役割が残っていても在籍が終了した本人は編集不可。 */
    void checkActiveTeamMemberOrNotFound(Long actorUserId, TeamPageEntity page) {
        if (!scopeContentAccessGate.isActiveRegularTeamMember(actorUserId, page.getTeamId())) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
    }

    /** TEAM の個別紹介削除のみ、対象スコープの管理者または委任済み副管理者に限る。 */
    boolean checkProfileDeleteOrNotFound(Long actorUserId, TeamPageEntity page) {
        if (page.getTeamId() == null) {
            return checkPageAdminOrNotFound(actorUserId, page);
        }
        if (!accessControlService.hasAdminOrPermissionInScope(
                actorUserId, page.getTeamId(), SCOPE_TEAM, "MANAGE_CONTENT")) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        return true;
    }

    private Long resolveScopeId(TeamPageEntity page) {
        return page.getTeamId() != null ? page.getTeamId() : page.getOrganizationId();
    }

    private String resolveScopeType(TeamPageEntity page) {
        return page.getTeamId() != null ? SCOPE_TEAM : SCOPE_ORGANIZATION;
    }
}
