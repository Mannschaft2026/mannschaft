package com.mannschaft.app.member.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.member.repository.TeamPageSectionRepository;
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

/** CMP-260918-0508 AC-4: 対象チームへの委任を伴う個別紹介削除。 */
@ExtendWith(MockitoExtension.class)
class MemberProfileDeleteAuthorizationTest {
    private static final long TEAM_ID = 17L;
    private static final long PAGE_ID = 31L;
    private static final long PROFILE_ID = 43L;
    private static final long ACTOR_ID = 59L;
    @Mock private MemberProfileRepository profiles;
    @Mock private TeamPageRepository pages;
    @Mock private TeamPageSectionRepository sections;
    @Mock private MemberMapper mapper;
    @Mock private MemberProfileSelfEditWriter writer;
    @Mock private AccessControlService access;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private MemberSubtabVisibilityService visibility;
    private MemberProfileService service;
    private MemberProfileEntity profile;

    @BeforeEach
    void setUp() {
        TeamPageService pageService = new TeamPageService(
                pages, sections, profiles, mapper, access, scopeContentAccessGate, visibility,
                new TeamPageSelfEditWriter(pages),
                PassThroughMemberPageWriter.of(id -> pages.findById(id).orElse(null)));
        service = new MemberProfileService(profiles, pageService, mapper, writer,
                PassThroughMemberPageWriter.of(id -> pages.findById(id).orElse(null)));
        profile = MemberProfileEntity.builder().teamPageId(PAGE_ID).userId(101L).displayName("紹介").build();
        TeamPageEntity page = TeamPageEntity.builder().teamId(TEAM_ID).build();
        given(profiles.findById(PROFILE_ID)).willReturn(Optional.of(profile));
        given(pages.findById(PAGE_ID)).willReturn(Optional.of(page));
    }

    @Test
    @DisplayName("対象チームの委任なしDEPUTY_ADMINは削除できない")
    void 委任なし副管理者は削除できない() {
        org.mockito.Mockito.lenient().when(access.isAdminOrAbove(ACTOR_ID, TEAM_ID, "TEAM")).thenReturn(true);

        assertThatThrownBy(() -> service.deleteProfile(ACTOR_ID, PROFILE_ID)).isInstanceOf(BusinessException.class);
        verify(profiles, never()).delete(profile);
    }

    @Test
    @DisplayName("対象チームのMANAGE_CONTENT委任済みDEPUTY_ADMINは削除できる")
    void 委任済み副管理者は削除できる() {
        given(access.hasAdminOrDelegatedPermissionInScope(ACTOR_ID, TEAM_ID, "TEAM", "MANAGE_CONTENT")).willReturn(true);

        service.deleteProfile(ACTOR_ID, PROFILE_ID);

        verify(profiles).delete(profile);
    }

    @Test
    @DisplayName("別チームだけに管理権限があっても対象は削除できない")
    void 別チームの管理者は削除できない() {
        assertThatThrownBy(() -> service.deleteProfile(ACTOR_ID, PROFILE_ID)).isInstanceOf(BusinessException.class);
        verify(profiles, never()).delete(profile);
    }
}
