package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.dto.BulkCreateMemberRequest;
import com.mannschaft.app.member.dto.BulkCreateMemberResponse;
import com.mannschaft.app.member.dto.CopyMembersRequest;
import com.mannschaft.app.member.dto.CopyMembersResponse;
import com.mannschaft.app.member.dto.CreateMemberProfileRequest;
import com.mannschaft.app.member.dto.MemberLookupResponse;
import com.mannschaft.app.member.dto.MemberProfileResponse;
import com.mannschaft.app.member.dto.ReorderRequest;
import com.mannschaft.app.member.dto.SelfEditMemberProfileRequest;
import com.mannschaft.app.member.dto.ReorderResponse;
import com.mannschaft.app.member.dto.UpdateMemberProfileRequest;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * メンバープロフィールサービス。プロフィールのCRUD・一括登録・コピー・並び替え・検索を担当する。
 *
 * <p><b>TX 境界（PR #3387 D-3T 根治）</b>: クラス単位の {@code @Transactional} を付けない。閲覧系メソッドは
 * 他ドメインの権限確認（{@code AccessControlService}）を読むので、member の TX の外で走らせる
 * （付けると権限確認が member の TX に入り、D-3T が赤になる）。書き込みも TX 外で認可し、保存は
 * {@link MemberPageWriter} の単一 TX に渡す。閲覧で生じる短い隙の扱いは
 * docs/features/F06.6_member_subtab_visibility.md「TX 境界とレース」節を参照。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberProfileService {

    private final MemberProfileRepository profileRepository;
    private final TeamPageService pageService;
    private final MemberMapper memberMapper;
    private final MemberProfileSelfEditWriter selfEditWriter;
    private final MemberPageWriter pageWriter;

    private static final int BULK_LIMIT = 100;
    private static final int REORDER_LIMIT = 100;

    /**
     * メンバープロフィール一覧をページング取得する。
     */
    public Page<MemberProfileResponse> listProfiles(Long actorUserId, Long teamPageId, Pageable pageable) {
        TeamPageEntity page = pageService.findPageOrThrow(teamPageId);
        pageService.checkPageViewableOrNotFound(actorUserId, page);
        // 検分修正（3巡目・P1）: checkPageViewableOrNotFound は「紹介」サブタブ PUBLIC/SUPPORTER 設定で
        // 通過した非会員も弾かない（外側の門）。組織スコープでは管理者かどうかを見て、非管理者には
        // is_visible=false の行を除外する（内側の扉）。管理者は編集用途のため全件取得する。
        // PR #3387 裁可3: 非表示行の除外は組織スコープだけに効かせる。チームスコープの会員には
        // PR 前どおり非表示行も含めて返す。
        boolean includeHidden = !isOrganizationPage(page) || pageService.isPageAdmin(actorUserId, page);
        Page<MemberProfileEntity> result = includeHidden
                ? profileRepository.findByTeamPageIdOrderBySortOrder(teamPageId, pageable)
                : profileRepository.findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(teamPageId, pageable);
        return result.map(memberMapper::toMemberProfileResponse);
    }

    /**
     * メンバープロフィール詳細を取得する。
     *
     * <p>URL に teamPageId を含まない bare id エンドポイントのため、entity 由来（teamPageId経由の
     * ページ）スコープで認可判定する（Wave3-B2 member BOLA対策）。</p>
     */
    public MemberProfileResponse getProfile(Long actorUserId, Long profileId) {
        MemberProfileEntity entity = findProfileOrThrow(profileId);
        TeamPageEntity page = ProfilePageConcealment.conceal(() -> {
            TeamPageEntity found = pageService.findPageOrThrow(entity.getTeamPageId());
            pageService.checkPageViewableOrNotFound(actorUserId, found);
            return found;
        });
        // 検分修正（3巡目・P1）: 組織スコープの非管理者には非表示（is_visible=false）プロフィールを見せない。
        // 個別 id を直打ちされても存在を漏らさないため、見つからない場合と同じ 404 秘匿にする
        // （Wave3-B2 BOLA対策のパターンを踏襲）。PR #3387 裁可3: チームスコープには適用しない。
        if (Boolean.FALSE.equals(entity.getIsVisible()) && isOrganizationPage(page)
                && !pageService.isPageAdmin(actorUserId, page)) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
        return memberMapper.toMemberProfileResponse(entity);
    }

    /**
     * メンバープロフィールを作成する。
     */
    public MemberProfileResponse createProfile(Long actorUserId, CreateMemberProfileRequest request) {
        // ページ存在確認 + entity 由来スコープで ADMIN 以上検証（Wave3-B2 member 認可根治）
        TeamPageEntity page = pageService.findPageOrThrow(request.getTeamPageId());
        boolean draftAllowed = pageService.checkPageAdminOrNotFound(actorUserId, page);

        return pageWriter.write(request.getTeamPageId(), draftAllowed, locked -> {
            // ユーザー重複チェック
            if (request.getUserId() != null &&
                    profileRepository.existsByTeamPageIdAndUserId(request.getTeamPageId(), request.getUserId())) {
                throw new BusinessException(MemberErrorCode.DUPLICATE_USER);
            }

            MemberProfileEntity entity = MemberProfileEntity.builder()
                    .teamPageId(request.getTeamPageId())
                    .userId(request.getUserId())
                    .displayName(request.getDisplayName())
                    .memberNumber(request.getMemberNumber())
                    .photoS3Key(request.getPhotoS3Key())
                    .bio(request.getBio())
                    .position(request.getPosition())
                    .customFieldValues(request.getCustomFieldValues())
                    .build();

            MemberProfileEntity saved = profileRepository.save(entity);
            log.info("プロフィール作成: profileId={}, teamPageId={}", saved.getId(), request.getTeamPageId());
            return memberMapper.toMemberProfileResponse(saved);
        });
    }

    /**
     * メンバープロフィールを更新する。
     */
    public MemberProfileResponse updateProfile(Long actorUserId, Long profileId, UpdateMemberProfileRequest request) {
        Long pageId = findProfileOrThrow(profileId).getTeamPageId();
        boolean draftAllowed = ProfilePageConcealment.conceal(() ->
                pageService.checkPageAdminOrNotFound(actorUserId, pageService.findPageOrThrow(pageId)));

        return pageWriter.write(pageId, draftAllowed, locked -> {
            MemberProfileEntity entity = findProfileOrThrow(profileId);
            Integer sortOrder = request.getSortOrder() != null ? request.getSortOrder() : entity.getSortOrder();
            Boolean isVisible = request.getIsVisible() != null ? request.getIsVisible() : entity.getIsVisible();

            entity.update(request.getDisplayName(), request.getMemberNumber(),
                    request.getPhotoS3Key(), request.getBio(), request.getPosition(),
                    request.getCustomFieldValues(), sortOrder, isVisible);

            MemberProfileEntity saved = profileRepository.save(entity);
            log.info("プロフィール更新: profileId={}", profileId);
            return memberMapper.toMemberProfileResponse(saved);
        });
    }

    /** 本人の在籍・閲覧権限とページ設定を確認し、許可項目だけを部分更新する。 */
    public MemberProfileResponse selfEditProfile(Long actorUserId, Long profileId, SelfEditMemberProfileRequest request) {
        MemberProfileEntity entity = findProfileOrThrow(profileId);
        TeamPageEntity page = ProfilePageConcealment.conceal(() -> {
            TeamPageEntity found = pageService.findPageOrThrow(entity.getTeamPageId());
            if (found.getTeamId() == null || !actorUserId.equals(entity.getUserId())) {
                throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
            }
            pageService.checkActiveTeamMemberOrNotFound(actorUserId, found);
            pageService.checkPageMemberRoleOrNotFound(actorUserId, found);
            pageService.checkPageViewableOrNotFound(actorUserId, found);
            return found;
        });
        if (!Boolean.TRUE.equals(page.getAllowSelfEdit())) {
            throw new BusinessException(MemberErrorCode.SELF_EDIT_NOT_ALLOWED);
        }
        return selfEditWriter.write(profileId, actorUserId, page.getId(), page.getTeamId(), request);
    }

    /**
     * メンバープロフィールを削除する。
     */
    public void deleteProfile(Long actorUserId, Long profileId) {
        Long pageId = findProfileOrThrow(profileId).getTeamPageId();
        boolean draftAllowed = ProfilePageConcealment.conceal(() ->
                pageService.checkProfileDeleteOrNotFound(actorUserId, pageService.findPageOrThrow(pageId)));
        pageWriter.write(pageId, draftAllowed, locked -> {
            profileRepository.delete(findProfileOrThrow(profileId));
            log.info("プロフィール削除: profileId={}", profileId);
            return null;
        });
    }

    /**
     * メンバープロフィールを一括登録する。
     */
    public BulkCreateMemberResponse bulkCreate(Long actorUserId, BulkCreateMemberRequest request) {
        if (request.getMembers().size() > BULK_LIMIT) {
            throw new BusinessException(MemberErrorCode.BULK_LIMIT_EXCEEDED);
        }

        // ページ存在確認 + entity 由来スコープで ADMIN 以上検証（Wave3-B2 member 認可根治）
        TeamPageEntity page = pageService.findPageOrThrow(request.getTeamPageId());
        boolean draftAllowed = pageService.checkPageAdminOrNotFound(actorUserId, page);

        return pageWriter.write(request.getTeamPageId(), draftAllowed, locked -> saveBulk(request));
    }

    private BulkCreateMemberResponse saveBulk(BulkCreateMemberRequest request) {

        int createdCount = 0;
        List<Long> skippedUserIds = new ArrayList<>();

        for (BulkCreateMemberRequest.BulkMemberItem item : request.getMembers()) {
            if (item.getUserId() != null &&
                    profileRepository.existsByTeamPageIdAndUserId(request.getTeamPageId(), item.getUserId())) {
                skippedUserIds.add(item.getUserId());
                continue;
            }

            MemberProfileEntity entity = MemberProfileEntity.builder()
                    .teamPageId(request.getTeamPageId())
                    .userId(item.getUserId())
                    .displayName(item.getDisplayName())
                    .memberNumber(item.getMemberNumber())
                    .photoS3Key(item.getPhotoS3Key())
                    .bio(item.getBio())
                    .position(item.getPosition())
                    .customFieldValues(item.getCustomFields())
                    .build();

            profileRepository.save(entity);
            createdCount++;
        }

        log.info("プロフィール一括登録: teamPageId={}, created={}, skipped={}",
                request.getTeamPageId(), createdCount, skippedUserIds.size());

        return new BulkCreateMemberResponse(createdCount, skippedUserIds.size(), skippedUserIds);
    }

    /**
     * 前年度ページからメンバーをコピーする。
     */
    public CopyMembersResponse copyMembers(Long actorUserId, Long targetPageId, CopyMembersRequest request) {
        // ターゲットページ存在確認 + ADMIN 以上検証（コピー書き込み先の変更系権限。Wave3-B2 member 認可根治）
        TeamPageEntity targetPage = pageService.findPageOrThrow(targetPageId);
        boolean targetDraftAllowed = pageService.checkPageAdminOrNotFound(actorUserId, targetPage);

        // AC-29: 同一ページをコピー元にすることは常に無意味な操作であり、コピー元の読み出し（存在確認・
        // スコープ照合・MEMBER 以上検証）より前に弾く（コピー元へは一切アクセスしない）。
        if (targetPageId.equals(request.getSourcePageId())) {
            throw new BusinessException(MemberErrorCode.INVALID_SOURCE_PAGE);
        }

        // コピー元ページ存在確認。PR #3387 裁可1: コピー元はコピー先と同じスコープ（scopeType・scopeId が
        // 一致）のページに限る。別スコープのページは存在を明かさず 404（PAGE_NOT_FOUND）で拒否する
        // （他スコープの会員情報を複製で持ち出すデータ流出経路を塞ぐ）。
        TeamPageEntity sourcePage = pageService.findPageOrThrow(request.getSourcePageId());
        if (!isSameScope(targetPage, sourcePage)) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        // コピー元は MEMBER 以上であること（業務操作のため、サブタブ公開設定の緩和は効かせない）
        boolean sourceDraftAllowed = pageService.checkPageMemberRoleOrNotFound(actorUserId, sourcePage);

        return pageWriter.writeCopy(request.getSourcePageId(), sourceDraftAllowed, targetPageId, targetDraftAllowed,
                () -> saveCopies(targetPageId, request));
    }

    private CopyMembersResponse saveCopies(Long targetPageId, CopyMembersRequest request) {
        List<MemberProfileEntity> sourceMembers =
                profileRepository.findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(request.getSourcePageId());

        // コピー先の登録済みユーザーを1回の問い合わせでまとめて取得する（件数ぶんの exists 発行を避ける）
        List<Long> sourceUserIds = sourceMembers.stream()
                .map(MemberProfileEntity::getUserId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        Set<Long> existingUserIds = sourceUserIds.isEmpty()
                ? Set.of()
                : new java.util.HashSet<>(profileRepository.findUserIdsByTeamPageIdAndUserIdIn(targetPageId, sourceUserIds));

        List<MemberProfileEntity> copies = new ArrayList<>();
        List<Long> skippedUserIds = new ArrayList<>();

        for (MemberProfileEntity source : sourceMembers) {
            if (source.getUserId() != null && existingUserIds.contains(source.getUserId())) {
                skippedUserIds.add(source.getUserId());
                continue;
            }

            MemberProfileEntity copy = MemberProfileEntity.builder()
                    .teamPageId(targetPageId)
                    .userId(source.getUserId())
                    .displayName(source.getDisplayName())
                    .memberNumber(source.getMemberNumber())
                    .photoS3Key(source.getPhotoS3Key())
                    .bio(source.getBio())
                    .position(source.getPosition())
                    .customFieldValues(source.getCustomFieldValues())
                    .sortOrder(source.getSortOrder())
                    .build();

            copies.add(copy);
        }
        profileRepository.saveAll(copies);
        int copiedCount = copies.size();

        log.info("メンバーコピー: sourcePageId={}, targetPageId={}, copied={}, skipped={}",
                request.getSourcePageId(), targetPageId, copiedCount, skippedUserIds.size());

        return new CopyMembersResponse(copiedCount, skippedUserIds.size(), skippedUserIds);
    }

    /**
     * メンバーの表示順を一括更新する。
     */
    public ReorderResponse reorderMembers(Long actorUserId, ReorderRequest request) {
        if (request.getOrders().size() > REORDER_LIMIT) {
            throw new BusinessException(MemberErrorCode.REORDER_LIMIT_EXCEEDED);
        }

        // ページ存在確認 + entity 由来スコープで ADMIN 以上検証（Wave3-B2 member 認可根治）
        TeamPageEntity page = pageService.findPageOrThrow(request.getTeamPageId());
        boolean draftAllowed = pageService.checkPageAdminOrNotFound(actorUserId, page);

        return pageWriter.write(request.getTeamPageId(), draftAllowed, locked -> saveOrders(request));
    }

    private ReorderResponse saveOrders(ReorderRequest request) {

        int updatedCount = 0;
        for (ReorderRequest.OrderItem item : request.getOrders()) {
            profileRepository.findById(item.getId()).ifPresent(entity -> {
                // BOLA対策: request.teamPageId 配下のプロフィールのみ並び替え対象とする
                // （他ページの id を紛れ込ませた越境書き込みを拒否）
                if (entity.getTeamPageId().equals(request.getTeamPageId())) {
                    entity.updateSortOrder(item.getSortOrder());
                    profileRepository.save(entity);
                }
            });
            updatedCount++;
        }

        log.info("メンバー並び替え: teamPageId={}, updatedCount={}",
                request.getTeamPageId(), updatedCount);

        return new ReorderResponse(updatedCount);
    }

    /**
     * メンバー番号・表示名でメンバーを検索する（コンボボックス用）。
     */
    public List<MemberLookupResponse> lookupMembers(Long actorUserId, Long teamPageId, String query, int limit) {
        // teamPageId は必須パラメータ（Wave3-B2 member 認可根治）。分岐の外で必ず認可チェックを通す
        // ことで、「if の中にしか認可判定が無く未指定時に素通りする」構造を排除する。
        // PR #3387 裁可2: 会員の番号・氏名を引き当てる業務操作のため MEMBER 以上に限る
        // （サブタブ公開設定の緩和は効かせない）。
        TeamPageEntity page = pageService.findPageOrThrow(teamPageId);
        pageService.checkPageMemberRoleOrNotFound(actorUserId, page);
        String numberQuery = query + "%";
        String nameQuery = "%" + query + "%";
        // limit が 0・負数のときは PageRequest が例外（500）になるため、リポジトリの前例
        // （Math.max(1, Math.min(size, MAX))）に合わせて 1〜20 に丸める。
        Pageable pageable = PageRequest.of(0, Math.max(1, Math.min(limit, 20)));

        List<MemberProfileEntity> entities = profileRepository.lookupMembers(
                teamPageId, numberQuery, nameQuery, query, pageable);

        return memberMapper.toMemberLookupResponseList(entities);
    }

    /**
     * 組織スコープのページかどうか（teamId を持たないページは組織スコープ）。
     */
    private static boolean isOrganizationPage(TeamPageEntity page) {
        return page.getTeamId() == null;
    }

    /**
     * 2つのページが同じスコープ（scopeType・scopeId とも一致）に属するかどうか。
     */
    private static boolean isSameScope(TeamPageEntity a, TeamPageEntity b) {
        if (isOrganizationPage(a) != isOrganizationPage(b)) {
            return false;
        }
        Long scopeIdA = isOrganizationPage(a) ? a.getOrganizationId() : a.getTeamId();
        Long scopeIdB = isOrganizationPage(b) ? b.getOrganizationId() : b.getTeamId();
        return scopeIdA != null && scopeIdA.equals(scopeIdB);
    }

    /**
     * プロフィールエンティティを取得する。存在しない場合は例外をスローする。
     */
    MemberProfileEntity findProfileOrThrow(Long profileId) {
        return profileRepository.findById(profileId)
                .orElseThrow(() -> new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND));
    }
}
