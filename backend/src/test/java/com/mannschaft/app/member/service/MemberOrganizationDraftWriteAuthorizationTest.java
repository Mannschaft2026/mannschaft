package com.mannschaft.app.member.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.PageType;
import com.mannschaft.app.member.dto.CopyMembersRequest;
import com.mannschaft.app.member.dto.PublishRequest;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.member.repository.TeamPageSectionRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 組織の年度下書きへの書き込みは、閲覧と同じ明示委任（実効 MANAGE_CONTENT）を要する。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MemberOrganizationDraftWriteAuthorizationTest {
    private static final long ORG_ID = 17L;
    private static final long DRAFT_ID = 31L;
    private static final long PUBLISHED_ID = 32L;
    private static final long ACTOR_ID = 59L;
    private static final String SCOPE = "ORGANIZATION";

    @Mock private MemberProfileRepository profiles;
    @Mock private TeamPageRepository pages;
    @Mock private TeamPageSectionRepository sections;
    @Mock private MemberMapper mapper;
    @Mock private MemberProfileSelfEditWriter selfEditWriter;
    @Mock private AccessControlService access;
    @Mock private ScopeContentAccessGate gate;
    @Mock private MemberSubtabVisibilityService visibility;

    private TeamPageService pageService;
    private MemberProfileService profileService;
    private TeamPageEntity draft;
    private TeamPageEntity published;

    @BeforeEach
    void setUp() {
        MemberPageWriter writer = PassThroughMemberPageWriter.of(id -> pages.findById(id).orElse(null));
        pageService = new TeamPageService(pages, sections, profiles, mapper, access, gate, visibility,
                new TeamPageSelfEditWriter(pages), writer);
        profileService = new MemberProfileService(profiles, pageService, mapper, selfEditWriter, writer);
        draft = page(PageStatus.DRAFT);
        published = page(PageStatus.PUBLISHED);
        given(pages.findById(DRAFT_ID)).willReturn(Optional.of(draft));
        given(pages.findById(PUBLISHED_ID)).willReturn(Optional.of(published));
        given(pages.save(any(TeamPageEntity.class))).willAnswer(i -> i.getArgument(0));
        given(access.isAdminOrAbove(ACTOR_ID, ORG_ID, SCOPE)).willReturn(true);
        given(access.hasRoleOrAbove(ACTOR_ID, ORG_ID, SCOPE, "MEMBER")).willReturn(true);
    }

    private static TeamPageEntity page(PageStatus status) {
        return TeamPageEntity.builder().organizationId(ORG_ID).pageType(PageType.YEARLY)
                .status(status).slug("y").build();
    }

    private Map<String, ThrowingCallable> writesToDraft() {
        return Map.of(
                "状態変更", () -> pageService.changeStatus(ACTOR_ID, DRAFT_ID, new PublishRequest("PUBLISHED")),
                "トークン発行", () -> pageService.issuePreviewToken(ACTOR_ID, DRAFT_ID),
                "トークン失効", () -> pageService.revokePreviewToken(ACTOR_ID, DRAFT_ID),
                "削除", () -> pageService.deletePage(ACTOR_ID, DRAFT_ID),
                "コピー先", () -> profileService.copyMembers(ACTOR_ID, DRAFT_ID, new CopyMembersRequest(PUBLISHED_ID)),
                "コピー元", () -> profileService.copyMembers(ACTOR_ID, PUBLISHED_ID, new CopyMembersRequest(DRAFT_ID)),
                "番号検索", () -> profileService.lookupMembers(ACTOR_ID, DRAFT_ID, "1", 10));
    }

    @Test
    @DisplayName("委任の無い副管理者は下書きへの操作がすべて 404 で、何も保存されない")
    void 委任なしは拒否() {
        writesToDraft().forEach((name, call) -> assertThatThrownBy(call).as(name)
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(MemberErrorCode.PAGE_NOT_FOUND)));

        assertThat(draft.getStatus()).isEqualTo(PageStatus.DRAFT);
        assertThat(draft.getPreviewToken()).isNull();
        assertThat(draft.getDeletedAt()).isNull();
        verify(pages, never()).save(any(TeamPageEntity.class));
        verify(profiles, never()).saveAll(any());
    }

    @Test
    @DisplayName("明示委任された副管理者は状態変更・トークン発行・コピー先への操作ができる")
    void 委任ありは許可() {
        given(access.hasPermission(ACTOR_ID, ORG_ID, SCOPE, "MANAGE_CONTENT")).willReturn(true);
        given(profiles.findByTeamPageIdAndIsVisibleTrueOrderBySortOrder(PUBLISHED_ID)).willReturn(List.of());

        pageService.issuePreviewToken(ACTOR_ID, DRAFT_ID);
        assertThat(draft.getPreviewToken()).isNotNull();
        profileService.copyMembers(ACTOR_ID, DRAFT_ID, new CopyMembersRequest(PUBLISHED_ID));
        pageService.changeStatus(ACTOR_ID, DRAFT_ID, new PublishRequest("PUBLISHED"));

        assertThat(draft.getStatus()).isEqualTo(PageStatus.PUBLISHED);
    }

    @Test
    @DisplayName("認可の後に下書きへ変わったページには、委任の無い副管理者は書き込めない")
    void 認可後に下書きへ変わったら拒否() {
        given(pages.findById(PUBLISHED_ID)).willReturn(Optional.of(published), Optional.of(draft));

        assertThatThrownBy(() -> pageService.issuePreviewToken(ACTOR_ID, PUBLISHED_ID))
                .isInstanceOf(BusinessException.class);
        assertThat(draft.getPreviewToken()).isNull();
    }
}
