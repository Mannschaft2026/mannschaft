package com.mannschaft.app.family.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.filter.AdminImpersonationFilter;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.security.PrivateSelfAccessGuard;
import com.mannschaft.app.family.CareCategory;
import com.mannschaft.app.family.CareLinkStatus;
import com.mannschaft.app.family.dto.CareLinkResponse;
import com.mannschaft.app.family.service.CareLinkService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** ケア対象者一覧の本人スコープと、既存の表示名欄を検証する。 */
class CareLinkControllerTest {

    private static final long WATCHER_ID = 1L;
    private static final long FIRST_CHILD = 10L;
    private static final long SECOND_CHILD = 11L;
    private static final String PATH = "/api/v1/me/care-links/recipients";

    private MockMvc mockMvc;
    private final CareLinkService careLinkService = mock(CareLinkService.class);
    private final NameResolverService nameResolverService = mock(NameResolverService.class);

    @BeforeEach
    void setUpPrincipal() {
        var controller = new CareLinkController(careLinkService, nameResolverService, new PrivateSelfAccessGuard());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new AdminImpersonationFilter(new ObjectMapper()))
                .build();
        var principal = new UsernamePasswordAuthenticationToken(String.valueOf(WATCHER_ID), null, List.of());
        SecurityContextHolder.getContext().setAuthentication(principal);
    }

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("本人の有効な児童2人に、それぞれのニックネームを返す")
    void returnsNicknamesOnlyForActiveChildrenOfViewer() throws Exception {
        given(careLinkService.getActiveLinksForWatcher(WATCHER_ID)).willReturn(List.of(
                link(FIRST_CHILD, WATCHER_ID, CareCategory.MINOR, CareLinkStatus.ACTIVE),
                link(SECOND_CHILD, WATCHER_ID, CareCategory.MINOR, CareLinkStatus.ACTIVE),
                link(12L, WATCHER_ID, CareCategory.GENERAL_FAMILY, CareLinkStatus.ACTIVE),
                link(13L, WATCHER_ID, CareCategory.MINOR, CareLinkStatus.PENDING),
                link(14L, 2L, CareCategory.MINOR, CareLinkStatus.ACTIVE)));
        given(nameResolverService.resolveUserDisplayNames(List.of(FIRST_CHILD, SECOND_CHILD)))
                .willReturn(Map.of(FIRST_CHILD, "合成児童甲", SECOND_CHILD, "合成児童乙"));

        mockMvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].careRecipientDisplayName").value("合成児童甲"))
                .andExpect(jsonPath("$.data[1].careRecipientDisplayName").value("合成児童乙"))
                .andExpect(jsonPath("$.data[2].careRecipientDisplayName").doesNotExist())
                .andExpect(jsonPath("$.data[3].careRecipientDisplayName").doesNotExist())
                .andExpect(jsonPath("$.data[4].careRecipientDisplayName").doesNotExist())
                .andExpect(jsonPath("$.data[0].watcherDisplayName").doesNotExist())
                .andExpect(header().string("Cache-Control", "no-store"));

        verify(nameResolverService).resolveUserDisplayNames(List.of(FIRST_CHILD, SECOND_CHILD));
    }

    @Test
    @DisplayName("管理者変身中は既存の一覧応答を維持し、新たな児童名は解決しない")
    void preservesExistingResponseWithoutNamesDuringImpersonation() throws Exception {
        given(careLinkService.getActiveLinksForWatcher(WATCHER_ID)).willReturn(List.of(
                link(FIRST_CHILD, WATCHER_ID, CareCategory.MINOR, CareLinkStatus.ACTIVE)));

        var administrator = new UsernamePasswordAuthenticationToken("99", null,
                List.of(new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN")));
        SecurityContextHolder.getContext().setAuthentication(administrator);
        mockMvc.perform(get(PATH).header(AdminImpersonationFilter.HEADER_IMPERSONATE, WATCHER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].careRecipientUserId").value(FIRST_CHILD))
                .andExpect(jsonPath("$.data[0].careRecipientDisplayName").doesNotExist());

        verifyNoInteractions(nameResolverService);
    }

    @Test
    @DisplayName("既存の見守り者・保留中招待一覧では児童名を追加しない")
    void leavesOtherListEndpointsUnchanged() throws Exception {
        given(careLinkService.getActiveLinksForCareRecipient(WATCHER_ID)).willReturn(List.of(
                link(WATCHER_ID, FIRST_CHILD, CareCategory.MINOR, CareLinkStatus.ACTIVE)));
        given(careLinkService.getPendingInvitationsForUser(WATCHER_ID)).willReturn(List.of(
                link(FIRST_CHILD, WATCHER_ID, CareCategory.MINOR, CareLinkStatus.PENDING)));

        mockMvc.perform(get("/api/v1/me/care-links/watchers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].watcherUserId").value(FIRST_CHILD))
                .andExpect(jsonPath("$.data[0].careRecipientDisplayName").doesNotExist());
        mockMvc.perform(get("/api/v1/me/care-links/invitations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].careRecipientUserId").value(FIRST_CHILD))
                .andExpect(jsonPath("$.data[0].careRecipientDisplayName").doesNotExist());

        verifyNoInteractions(nameResolverService);
    }

    private static CareLinkResponse link(long childId, long watcherId, CareCategory category, CareLinkStatus status) {
        return CareLinkResponse.builder().careRecipientUserId(childId).watcherUserId(watcherId)
                .careCategory(category).status(status).build();
    }
}
