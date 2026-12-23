package com.mannschaft.app.actionmemo.controller;

import com.mannschaft.app.actionmemo.ActionMemoErrorCode;
import com.mannschaft.app.actionmemo.dto.ActionMemoListResponse;
import com.mannschaft.app.actionmemo.dto.ActionMemoResponse;
import com.mannschaft.app.actionmemo.enums.ActionMemoCategory;
import com.mannschaft.app.actionmemo.service.ActionMemoAdminService;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.mannschaft.app.common.security.AccessGuard;

/**
 * {@link ActionMemoDashboardController} の MockMvc 結合テスト（F02.5 Phase 4-β）。
 *
 * <ul>
 *   <li>ADMIN ユーザーはメンバーの WORK メモ一覧を取得できる</li>
 *   <li>非 ADMIN ユーザーは 403 が返る</li>
 * </ul>
 */
@WebMvcTest(ActionMemoDashboardController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("ActionMemoDashboardController 結合テスト")
class ActionMemoDashboardControllerTest {

    private static final Long ADMIN_USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long MEMBER_ID = 20L;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ActionMemoAdminService actionMemoAdminService;

    @MockitoBean
    private AuthTokenService authTokenService;

    @MockitoBean
    private UserLocaleCache userLocaleCache;

    // F14.1: ProxyInputContextFilter の依存解決用（@WebMvcTest コンテキストで JPA ロード防止）
    @MockitoBean
    private ProxyInputConsentRepository proxyInputConsentRepository;
    @MockitoBean
    private ProxyInputContext proxyInputContext;

    /** @WebMvcTest コンテキスト用: @EnableMethodSecurity 有効化後の SpEL ガード依存解決 */
    @MockitoBean
    private AccessGuard accessGuard;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(ADMIN_USER_ID, null, List.of()));
    }

    /**
     * CMP-261124-0159 PR-Z4: 親チーム上限の入口が付いていること。
     *
     * <p>本クラスの {@code @WebMvcTest} スライスはメソッドセキュリティを点火しない（{@code SecurityConfig} の
     * {@code @EnableMethodSecurity} はスライスに読み込まれない）ため、{@code @PreAuthorize} の実行時の拒否はここでは観測できない。
     * 実行時の拒否（上限を越える閲覧者・ロールだけ残った元管理者・親組織 ADMIN が部外者と同一の 403、SYSTEM_ADMIN は従来どおり）は
     * 実コンテキストの {@code ClosingZ4ScopeContentAccessMatrixIT}（R-actionmemo-1）が固定する。ここでは入口の式そのものを固定する。</p>
     */
    @Test
    @DisplayName("CMP-261124-0159 PR-Z4: 一覧の入口に親チーム上限の @PreAuthorize（withinTeamContentCapForRead）が付いている")
    void listMemberMemos_hasContentCapPreAuthorize() throws Exception {
        java.lang.reflect.Method method = java.util.Arrays.stream(ActionMemoDashboardController.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("listMemberMemos")).findFirst().orElseThrow();
        org.springframework.security.access.prepost.PreAuthorize pre =
                method.getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);
        org.assertj.core.api.Assertions.assertThat(pre).as("@PreAuthorize が無い").isNotNull();
        org.assertj.core.api.Assertions.assertThat(pre.value())
                .isEqualTo("@accessGuard.withinTeamContentCapForRead(authentication, #teamId) and @accessGuard.isActiveAccount(authentication)");
    }

    @Test
    @DisplayName("ADMIN: WORK メモ一覧を 200 で返す")
    void listMemberMemos_asAdmin_success() throws Exception {
        ActionMemoResponse memo = ActionMemoResponse.builder()
                .id(100L)
                .memoDate(LocalDate.of(2026, 5, 1))
                .content("チーム投稿メモ")
                .category(ActionMemoCategory.WORK)
                .postedTeamId(TEAM_ID)
                .createdAt(LocalDateTime.of(2026, 5, 1, 9, 0))
                .build();
        ActionMemoListResponse response = new ActionMemoListResponse(List.of(memo), null);

        given(actionMemoAdminService.listTeamMemberMemos(eq(TEAM_ID), eq(MEMBER_ID),
                eq(ADMIN_USER_ID), any(), anyInt())).willReturn(response);

        mockMvc.perform(get("/api/v1/teams/{teamId}/members/{memberId}/action-memos",
                        TEAM_ID, MEMBER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data[0].id").value(100))
                .andExpect(jsonPath("$.data[0].content").value("チーム投稿メモ"))
                .andExpect(jsonPath("$.next_cursor").doesNotExist());
    }

    @Test
    @DisplayName("非 ADMIN: DASHBOARD_FORBIDDEN で 403 が返る")
    void listMemberMemos_notAdmin_forbidden() throws Exception {
        willThrow(new BusinessException(ActionMemoErrorCode.ACTION_MEMO_DASHBOARD_FORBIDDEN))
                .given(actionMemoAdminService).listTeamMemberMemos(any(), any(), any(), any(), anyInt());

        mockMvc.perform(get("/api/v1/teams/{teamId}/members/{memberId}/action-memos",
                        TEAM_ID, MEMBER_ID))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("cursor パラメータ付きリクエストが正常に処理される")
    void listMemberMemos_withCursor_success() throws Exception {
        ActionMemoListResponse response = new ActionMemoListResponse(List.of(), null);

        given(actionMemoAdminService.listTeamMemberMemos(eq(TEAM_ID), eq(MEMBER_ID),
                eq(ADMIN_USER_ID), eq(99L), anyInt())).willReturn(response);

        mockMvc.perform(get("/api/v1/teams/{teamId}/members/{memberId}/action-memos",
                        TEAM_ID, MEMBER_ID)
                        .param("cursor", "99"))
                .andExpect(status().isOk());
    }
}
