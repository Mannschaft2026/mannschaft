package com.mannschaft.app.member.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.member.MemberMapper;
import com.mannschaft.app.member.PageStatus;
import com.mannschaft.app.member.PageType;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.member.repository.TeamPageSectionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** CMP-260926-0030: 組織下書きの認可失敗時は本文を返さず、一覧件数ぶん権限照会を増やさない。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-260926-0030 下書き権限照会の失敗と照会回数")
class TeamPageOrganizationDraftPermissionTest {
    private static final Long ACTOR = 991L;
    private static final Long ORG = 992L;
    private static final Long PAGE = 993L;
    private static final String ORGANIZATION = "ORGANIZATION";
    private static final String PERMISSION = "MANAGE_CONTENT";

    @Mock private TeamPageRepository pages;
    @Mock private TeamPageSectionRepository sections;
    @Mock private MemberProfileRepository profiles;
    @Mock private MemberMapper mapper;
    @Mock private AccessControlService access;
    @Mock private ScopeContentAccessGate contentGate;
    @Mock private MemberSubtabVisibilityService subtabs;
    @Mock private TeamPageSelfEditWriter selfEditWriter;
    @InjectMocks private TeamPageService service;

    @Test
    void 権限照会失敗で本文取得もマッピングも行わない() {
        given(pages.findById(PAGE)).willReturn(Optional.of(draft(PAGE)));
        given(access.isAdminOrAbove(ACTOR, ORG, ORGANIZATION)).willReturn(true);
        IllegalStateException failure = new IllegalStateException("認可基盤の照会失敗");
        given(access.hasPermission(ACTOR, ORG, ORGANIZATION, PERMISSION)).willThrow(failure);

        assertThatThrownBy(() -> service.getPage(ACTOR, PAGE)).isSameAs(failure);
        verifyNoInteractions(sections, profiles, mapper);
    }

    @Test
    void 一覧の権限照会失敗でページ検索を行わない() {
        given(access.isAdminOrAbove(ACTOR, ORG, ORGANIZATION)).willReturn(true);
        IllegalStateException failure = new IllegalStateException("認可基盤の照会失敗");
        given(access.hasPermission(ACTOR, ORG, ORGANIZATION, PERMISSION)).willThrow(failure);

        assertThatThrownBy(() -> service.listPages(ACTOR, null, ORG, PageRequest.of(0, 20))).isSameAs(failure);
        verifyNoInteractions(pages, sections, profiles, mapper);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 20})
    void 下書きの一覧件数に依存せず明示権限を一度だけ確認する(int count) {
        given(access.isAdminOrAbove(ACTOR, ORG, ORGANIZATION)).willReturn(true);
        given(access.hasPermission(ACTOR, ORG, ORGANIZATION, PERMISSION)).willReturn(true);
        List<TeamPageEntity> rows = IntStream.range(0, count).mapToObj(i -> draft(PAGE + i)).toList();
        var pageable = PageRequest.of(0, 20);
        given(pages.findByOrganizationIdOrderBySortOrder(ORG, pageable)).willReturn(new PageImpl<>(rows, pageable, count));

        service.listPages(ACTOR, null, ORG, pageable);

        verify(access).hasPermission(ACTOR, ORG, ORGANIZATION, PERMISSION);
        verify(pages, never()).findByOrganizationIdAndStatusOrderBySortOrder(any(), any(), any());
    }

    private TeamPageEntity draft(Long id) {
        return TeamPageEntity.builder().id(id).organizationId(ORG).title("下書き")
                .slug("draft-" + id).pageType(PageType.YEARLY).status(PageStatus.DRAFT).build();
    }
}
