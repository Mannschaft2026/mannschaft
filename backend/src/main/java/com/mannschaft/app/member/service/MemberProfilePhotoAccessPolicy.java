package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * チーム紹介写真へ到達するための認可ポリシー。
 *
 * <p>書き込みトランザクションを持たず、ページ由来の既存アクセス境界を先に評価する。これにより
 * 所属・本人・公開範囲の判定を写真保存処理から分離する。</p>
 */
@Component
@RequiredArgsConstructor
class MemberProfilePhotoAccessPolicy {

    private final MemberProfileRepository profileRepository;
    private final TeamPageService pageService;

    /** 本人アップロード用に、TEAMページ・現所属・本人・セルフ編集許可を確認する。 */
    AuthorizedProfile requireSelfEditableTeamProfile(Long profileId, Long actorUserId) {
        AuthorizedProfile authorized = loadTeamProfile(profileId);
        ProfilePageConcealment.conceal(() -> {
            pageService.checkActiveTeamMemberOrNotFound(actorUserId, authorized.page());
            pageService.checkPageMemberRoleOrNotFound(actorUserId, authorized.page());
            pageService.checkPageViewableOrNotFound(actorUserId, authorized.page());
            return null;
        });
        if (!actorUserId.equals(authorized.profile().getUserId())) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
        if (authorized.page().getStatus() != PageStatus.PUBLISHED
                || !Boolean.TRUE.equals(authorized.profile().getIsVisible())) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
        if (!Boolean.TRUE.equals(authorized.page().getAllowSelfEdit())) {
            throw new BusinessException(MemberErrorCode.SELF_EDIT_NOT_ALLOWED);
        }
        return authorized;
    }

    /** 表示用に既存の紹介ページ閲覧境界を確認する。 */
    AuthorizedProfile requireViewableTeamProfile(Long profileId, Long actorUserId) {
        AuthorizedProfile authorized = loadTeamProfile(profileId);
        ProfilePageConcealment.conceal(() -> {
            pageService.checkPageViewableOrNotFound(actorUserId, authorized.page());
            return null;
        });
        if ((authorized.page().getStatus() != PageStatus.PUBLISHED
                || !Boolean.TRUE.equals(authorized.profile().getIsVisible()))
                && !pageService.isPageAdmin(actorUserId, authorized.page())) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
        return authorized;
    }

    private AuthorizedProfile loadTeamProfile(Long profileId) {
        MemberProfileEntity profile = profileRepository.findById(profileId)
                .orElseThrow(() -> new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND));
        TeamPageEntity page = ProfilePageConcealment.conceal(
                () -> pageService.findPageOrThrow(profile.getTeamPageId()));
        if (page.getTeamId() == null) {
            throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
        }
        return new AuthorizedProfile(profile, page);
    }

    /** 認可済みのプロフィールとそのTEAMページ。 */
    record AuthorizedProfile(MemberProfileEntity profile, TeamPageEntity page) {
    }
}
