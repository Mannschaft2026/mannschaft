package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * チーム紹介写真の到達認可を固定する単体試験。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MemberProfilePhotoAccessPolicy 単体テスト")
class MemberProfilePhotoAccessPolicyTest {

    private static final Long PROFILE_ID = 41L;
    private static final Long PAGE_ID = 31L;
    private static final Long TEAM_ID = 17L;
    private static final Long MEMBER_ID = 59L;

    @Mock private MemberProfileRepository profileRepository;
    @Mock private TeamPageService pageService;

    private MemberProfilePhotoAccessPolicy policy;
    private MemberProfileEntity profile;
    private TeamPageEntity teamPage;

    @BeforeEach
    void setUp() {
        policy = new MemberProfilePhotoAccessPolicy(profileRepository, pageService);
        profile = MemberProfileEntity.builder()
                .teamPageId(PAGE_ID).userId(MEMBER_ID).displayName("紹介対象").build();
        teamPage = TeamPageEntity.builder().teamId(TEAM_ID).allowSelfEdit(true).status(PageStatus.PUBLISHED).build();
        given(profileRepository.findById(PROFILE_ID)).willReturn(Optional.of(profile));
        given(pageService.findPageOrThrow(PAGE_ID)).willReturn(teamPage);
    }

    @Test
    @DisplayName("アップロードは本人かつ現所属を既存の会員境界で確認する")
    void 本人と現在所属を確認する() {
        policy.requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID);

        verify(pageService).checkActiveTeamMemberOrNotFound(MEMBER_ID, teamPage);
        verify(pageService).checkPageMemberRoleOrNotFound(MEMBER_ID, teamPage);
        verify(pageService).checkPageViewableOrNotFound(MEMBER_ID, teamPage);
    }

    @Test
    @DisplayName("本人以外はプロフィール不在と同じ扱いで拒否する")
    void 別人を秘匿して拒否する() {
        assertThatThrownBy(() -> policy.requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID + 1))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("組織ページはTEAM写真経路から除外し閲覧境界を呼ばない")
    void 組織ページを除外する() {
        given(pageService.findPageOrThrow(PAGE_ID)).willReturn(
                TeamPageEntity.builder().organizationId(88L).allowSelfEdit(true).build());

        assertThatThrownBy(() -> policy.requireViewableTeamProfile(PROFILE_ID, MEMBER_ID))
                .isInstanceOf(BusinessException.class);

        verify(pageService, never()).checkPageViewableOrNotFound(MEMBER_ID, teamPage);
    }

    @Test
    @DisplayName("表示は既存の紹介ページ閲覧境界を通す")
    void 表示は既存閲覧境界を通す() {
        policy.requireViewableTeamProfile(PROFILE_ID, MEMBER_ID);

        verify(pageService).checkPageViewableOrNotFound(MEMBER_ID, teamPage);
    }

    @Test
    @DisplayName("非表示プロフィールは非管理者への写真署名を拒否する")
    void 非表示プロフィールを拒否する() {
        profile.update("紹介対象", null, null, null, null, null, 0, false);

        assertThatThrownBy(() -> policy.requireViewableTeamProfile(PROFILE_ID, MEMBER_ID))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("下書きページの写真は本人が差し替えできず、一般会員の閲覧もできない")
    void 下書きの写真は非管理者に出さない() {
        teamPage.changeStatus(PageStatus.DRAFT);
        assertThatThrownBy(() -> policy.requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.requireViewableTeamProfile(PROFILE_ID, MEMBER_ID))
                .isInstanceOf(BusinessException.class);
    }
}
