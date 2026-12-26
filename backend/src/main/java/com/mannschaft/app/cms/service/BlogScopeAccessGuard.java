package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ブログのスコープ（チーム／組織）の門（CMP-261007-2052）。
 *
 * <p>一覧・詳細の双方で、記事を読む<b>前</b>に「スコープの識別子（slug・数値文字列）をチームはチーム・
 * 組織は組織として解決し、実在・ACTIVE で、閲覧者がスコープ自体を見られること」を判定する。
 * 不存在・論理削除済み・PROVISIONED・閲覧不可は、slug・数値の別なくすべて呼び出し側が指定する同一の
 * 「不存在」エラーに畳む（存在秘匿）。</p>
 *
 * <p><b>なぜ {@code @Transactional} を付けず、Controller から先に呼ぶのか</b>: {@link BlogPostService} は
 * クラス単位で {@code @Transactional} のため、そこから他ドメイン（team / organization / F00 Resolver 経由の
 * auth）の Repository へ推移的に到達すると、取引が cms ドメインの外へ越境する（D-3T 番人、CLAUDE.md DB 設計の
 * 原則 #5）。本部品は取引を持たず、他ドメインの Service と F00 Checker をそれぞれの取引で呼ぶ。
 * 判定に失敗した例外もそれぞれの取引の中で完結するため、外側に rollback-only の取引が残らない。
 * {@link BlogPostService} には解決済みの ID だけを渡す。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogScopeAccessGuard {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final ContentVisibilityChecker contentVisibilityChecker;
    /** スコープ管理者の判定（CMP-261202-1047。書込の門 {@code BlogPostViewAccessGuard#canWrite} と同じ判定）。 */
    private final AccessControlService accessControlService;
    /** 個人ブログの持ち主の実在確認（CMP-261218-1621。退会者・不存在を同一 404 に畳む）。 */
    private final com.mannschaft.app.auth.service.UserStatusLookupService userStatusLookupService;

    /** 詳細用に解決したスコープ。チーム・組織のどちらか一方、または両方 null（個人記事）。 */
    public record ResolvedScope(Long teamId, Long organizationId) {
    }

    /**
     * 一覧用: チームの識別子を解決し、閲覧者が見られることを確認する。
     *
     * @return 内部チームID
     * @throws BusinessException 不存在・削除済み・PROVISIONED・閲覧不可（{@link CmsErrorCode#TEAM_NOT_FOUND}、404）
     */
    public Long resolveVisibleTeam(String teamIdStr, Long viewerUserId) {
        return resolveVisible(teamIdStr, true, viewerUserId, CmsErrorCode.TEAM_NOT_FOUND);
    }

    /**
     * 一覧用: 組織の識別子を解決し、閲覧者が見られることを確認する。
     *
     * @return 内部組織ID
     * @throws BusinessException 不存在・削除済み・PROVISIONED・閲覧不可（{@link CmsErrorCode#ORG_NOT_FOUND}、404）
     */
    public Long resolveVisibleOrganization(String organizationIdStr, Long viewerUserId) {
        return resolveVisible(organizationIdStr, false, viewerUserId, CmsErrorCode.ORG_NOT_FOUND);
    }

    /**
     * 詳細用: チーム（優先）または組織の識別子を解決し、閲覧者が見られることを確認する。
     * どちらも未指定（null/空白）なら個人記事として両方 null を返す。
     *
     * @throws BusinessException 不存在・削除済み・PROVISIONED・閲覧不可（{@link CmsErrorCode#POST_NOT_FOUND}、404）
     */
    public ResolvedScope resolveVisibleScopeForDetail(String teamIdStr, String organizationIdStr, Long viewerUserId) {
        if (!isBlank(teamIdStr)) {
            return new ResolvedScope(resolveVisible(teamIdStr, true, viewerUserId, CmsErrorCode.POST_NOT_FOUND), null);
        }
        if (!isBlank(organizationIdStr)) {
            return new ResolvedScope(null,
                    resolveVisible(organizationIdStr, false, viewerUserId, CmsErrorCode.POST_NOT_FOUND));
        }
        return new ResolvedScope(null, null);
    }

    /**
     * 詳細用: 個人記事経路の {@code userId} 文字列を解釈する。null・空白は未指定（null）、数値はその ID。
     * 数値でない値は記事不存在と同一の {@link CmsErrorCode#POST_NOT_FOUND}（404）。
     *
     * <p>{@code Long} で受けるとグローバルの slug 変換器が空白・非数値をチームの slug として解決しようとして
     * 別のエラーコードの 404 になり、「スコープ未指定は CMS_001」（AC-20）とそろわないため、文字列で受けてここで解く。</p>
     */
    public Long parsePersonalUserId(String userIdStr) {
        if (isBlank(userIdStr)) {
            return null;
        }
        Long id = parseLongOrNull(userIdStr.strip());
        if (id == null) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
        return id;
    }

    /**
     * 個人ブログ（一覧・詳細・{@code ?userId=} の詳細）の持ち主が退会していない実在ユーザーであることを確かめる
     * （CMP-261218-1621 裁可 3）。
     *
     * <p>退会者（users 行なし＝パージ済み・論理削除済み＝退会受付中・ID 0）と不存在ユーザーは、3経路とも同一の
     * {@link CmsErrorCode#POST_NOT_FOUND}（404）に畳む（存在秘匿。退会前の記事を旧 ID から辿らせない）。凍結など
     * 未退会のユーザーは対象外。照会は1回（{@link com.mannschaft.app.auth.service.UserStatusLookupService#exists}）。</p>
     *
     * @param ownerUserId 個人ブログの持ち主のユーザー ID
     * @throws BusinessException 退会者・不存在（{@link CmsErrorCode#POST_NOT_FOUND}、404）
     */
    public void assertPersonalBlogOwnerExists(Long ownerUserId) {
        if (!userStatusLookupService.exists(ownerUserId)) {
            throw new BusinessException(CmsErrorCode.POST_NOT_FOUND);
        }
    }

    /**
     * 一覧用: 閲覧者がチーム（{@code team=true}）または組織のスコープ管理者（ADMIN、または {@code MANAGE_CONTENT} を
     * 持つ DEPUTY_ADMIN）か（CMP-261202-1047、CMP-261207-0832 で書込の門に揃えた）。
     *
     * <p>書込の門（{@code BlogPostViewAccessGuard#canWrite}）と同じ
     * {@link AccessControlService#hasAdminOrDelegatedPermissionInScope}（{@code MANAGE_CONTENT}）で判定する。
     * {@code MANAGE_CONTENT} を持たない DEPUTY_ADMIN と SYSTEM_ADMIN だけを持つ人は false（一覧に非公開の記事を出さない）。
     * {@code BlogPostService} の取引の中でロールを引くと、取引が role ドメインの Repository へ越境する（D-3T）ため、
     * 取引の外の本部品で判定して結果の真偽だけを渡す。</p>
     *
     * @param viewerUserId 閲覧者（未ログインは null → false）
     * @param team         チームなら true、組織なら false
     * @param scopeId      門で解決済みの内部 ID
     */
    public boolean isScopeManager(Long viewerUserId, boolean team, Long scopeId) {
        if (viewerUserId == null || scopeId == null) {
            return false;
        }
        return accessControlService.hasAdminOrDelegatedPermissionInScope(viewerUserId, scopeId, team ? "TEAM" : "ORGANIZATION",
                BlogPostViewAccessGuard.MANAGE_CONTENT);
    }

    private Long resolveVisible(String idStr, boolean team, Long viewerUserId, CmsErrorCode notFound) {
        if (isBlank(idStr)) {
            throw new BusinessException(notFound);
        }
        String value = idStr.strip();
        try {
            Long id = parseLongOrNull(value);
            if (team) {
                if (id == null) {
                    // slug 解決は ACTIVE・未削除のチームに限る（TeamService 側の契約）
                    id = teamService.resolveTeamId(value);
                }
                teamService.assertActiveTeamExists(id);
                contentVisibilityChecker.assertCanView(ReferenceType.TEAM, id, viewerUserId);
            } else {
                if (id == null) {
                    id = organizationService.resolveOrgId(value);
                }
                organizationService.assertActiveOrganizationExists(id);
                contentVisibilityChecker.assertCanView(ReferenceType.ORGANIZATION, id, viewerUserId);
            }
            return id;
        } catch (BusinessException e) {
            // 不存在・削除済み・PROVISIONED・閲覧不可の区別を応答に出さない（存在秘匿）。
            throw new BusinessException(notFound);
        }
    }

    private static Long parseLongOrNull(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
