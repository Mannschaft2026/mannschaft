package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.common.security.AccessGuard;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import com.mannschaft.app.social.announcement.controller.AnnouncementBroadcastController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.mannschaft.app.social.announcement.dto.AudiencePreviewRequestDto;
import com.mannschaft.app.social.announcement.dto.AudiencePreviewResponseDto;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link AnnouncementBroadcastController} の MockMvc 結合テスト（F02.8）。
 *
 * <p>告知ウィザードのリクエスト/レスポンスが camelCase で授受されることを契約として検証する
 * （バグ1根治の回帰防止）。サービス層はモックし、JSON の入出力キーに焦点を当てる。</p>
 */
@WebMvcTest(AnnouncementBroadcastController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("AnnouncementBroadcastController 契約テスト（camelCase）")
class AnnouncementBroadcastControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AnnouncementWritePrecheck writePrecheck;

    @MockitoBean
    private AnnouncementBroadcastService broadcastService;

    @MockitoBean
    private com.mannschaft.app.todo.service.TodoWriteLifecycleService todoWriteLifecycleService;

    @MockitoBean
    private com.mannschaft.app.social.announcement.audience.BroadcastAudienceResolver audienceResolver;

    // フィルタ/メソッドセキュリティ コンテキストの依存解決用
    @MockitoBean
    private AuthTokenService authTokenService;
    @MockitoBean
    private UserLocaleCache userLocaleCache;
    @MockitoBean
    private ProxyInputConsentRepository proxyInputConsentRepository;
    @MockitoBean
    private ProxyInputContext proxyInputContext;
    @MockitoBean
    private AccessGuard accessGuard;

    @BeforeEach
    void setUpSecurityContext() {
        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of());
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @Test
    @DisplayName("camelCase ボディで POST すると 201 となり、レスポンス JSON キーが camelCase であること")
    void acceptsCamelCaseBodyAndReturnsCamelCaseResponse() throws Exception {
        // given: サービスは結果を返す
        BroadcastResult result = BroadcastResult.builder()
                .announcementFeedId(100L)
                .channel(AnnouncementChannel.SCHEDULE)
                .contentId(500L)
                .contentUrl("/teams/10/schedules/500")
                .targetRole("MEMBERS_AND_ABOVE")
                .targetTeamIds(List.of(1L, 2L))
                .priority("NORMAL")
                .createdAt(LocalDateTime.of(2026, 6, 30, 10, 0))
                .build();
        given(broadcastService.broadcast(any(BroadcastRequest.class))).willReturn(result);

        // camelCase リクエストボディ（FE が送る形）
        String body = """
                {
                  "channel": "SCHEDULE",
                  "targetRole": "MEMBERS_AND_ABOVE",
                  "templateId": null,
                  "priority": "NORMAL",
                  "expiresAt": null,
                  "content": {
                    "title": "テスト告知",
                    "description": "説明",
                    "startAt": "2026-07-01T10:00:00+09:00",
                    "endAt": "2026-07-01T12:00:00+09:00",
                    "allDay": false,
                    "location": "体育館"
                  }
                }
                """;

        // when / then
        mockMvc.perform(post("/api/v1/teams/{teamId}/broadcast", TEAM_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.announcementFeedId").value(100))
                .andExpect(jsonPath("$.data.contentId").value(500))
                .andExpect(jsonPath("$.data.contentUrl").value("/teams/10/schedules/500"))
                .andExpect(jsonPath("$.data.targetRole").value("MEMBERS_AND_ABOVE"))
                .andExpect(jsonPath("$.data.targetTeamIds").isArray())
                .andExpect(jsonPath("$.data.createdAt").exists())
                // snake_case キーは存在しないこと（外れ値の再混入防止）
                .andExpect(jsonPath("$.data.announcement_feed_id").doesNotExist())
                .andExpect(jsonPath("$.data.content_id").doesNotExist())
                .andExpect(jsonPath("$.data.target_role").doesNotExist());
    }

    @Test
    @DisplayName("必須フィールド（channel）欠落で POST すると 400 COMMON_001 となること")
    void rejectsMissingRequiredFieldWith400() throws Exception {
        // given: channel を欠落させた camelCase ボディ
        String body = """
                {
                  "targetRole": "MEMBERS_AND_ABOVE",
                  "content": { "title": "タイトル" }
                }
                """;

        // when / then
        mockMvc.perform(post("/api/v1/teams/{teamId}/broadcast", TEAM_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("snake_case キー（target_role）は binding されず @NotNull 違反で 400 COMMON_001 となること"
            + "（camelCase 強制の回帰防止・旧 snake_case 契約への逆戻り検出）")
    void rejectsSnakeCaseTargetRoleWith400() throws Exception {
        // given: targetRole の代わりに旧 snake_case の target_role を送る。
        // @JsonProperty 撤去後は target_role キーはどのフィールドにも binding されず、
        // 必須の targetRole が null のまま → @NotNull 違反になる。
        String body = """
                {
                  "channel": "SCHEDULE",
                  "target_role": "MEMBERS_AND_ABOVE",
                  "content": { "title": "x" }
                }
                """;

        // when / then
        mockMvc.perform(post("/api/v1/teams/{teamId}/broadcast", TEAM_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("D-3（実機E2E #4009）: 宛先プレビューは「チームを選ぶ」のチームを slug（組織チーム一覧の id）で受け付ける")
    void previewAcceptsTeamSlugs() throws Exception {
        given(audienceResolver.preview(eq(USER_ID), eq(ORG_ID), any(AudiencePreviewRequestDto.class)))
                .willReturn(new AudiencePreviewResponseDto(1, 0, List.of(), List.of(), false, List.of()));

        // FE（BroadcastStep1Audience）は GET /organizations/{slug}/teams の id（= チーム slug）をそのまま送る
        String body = """
                {"targetRole":"MEMBERS_AND_ABOVE","targetTeamIds":["t1-alpha"]}
                """;

        mockMvc.perform(post("/api/v1/organizations/{orgId}/broadcast/audience-preview", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<AudiencePreviewRequestDto> captor = ArgumentCaptor.forClass(AudiencePreviewRequestDto.class);
        verify(audienceResolver).preview(eq(USER_ID), eq(ORG_ID), captor.capture());
        assertThat(String.valueOf(captor.getValue().getTargetTeamIds())).isEqualTo("[t1-alpha]");
    }

    @Test
    @DisplayName("D-3（実機E2E #4009）: 組織告知の送信も slug で受け付け、応答の targetTeamIds も slug で返す")
    void broadcastToOrgAcceptsTeamSlugsAndReturnsSlugs() throws Exception {
        BroadcastResult result = BroadcastResult.builder()
                .announcementFeedId(101L)
                .channel(AnnouncementChannel.SCHEDULE)
                .contentId(501L)
                .contentUrl("/organizations/20/schedules/501")
                .targetRole("MEMBERS_AND_ABOVE")
                .targetTeamIds(List.of(7L))
                .priority("NORMAL")
                .createdAt(LocalDateTime.of(2026, 10, 21, 10, 0))
                .build();
        given(broadcastService.broadcast(any(BroadcastRequest.class))).willReturn(result);
        given(audienceResolver.teamSlugsOf(List.of(7L))).willReturn(List.of("t1-alpha"));

        String body = """
                {
                  "channel": "SCHEDULE",
                  "targetRole": "MEMBERS_AND_ABOVE",
                  "targetTeamIds": ["t1-alpha"],
                  "content": {
                    "title": "テスト告知",
                    "startAt": "2026-11-01T10:00:00+09:00",
                    "endAt": "2026-11-01T12:00:00+09:00",
                    "allDay": false
                  }
                }
                """;

        mockMvc.perform(post("/api/v1/organizations/{orgId}/broadcast", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.targetTeamIds[0]").value("t1-alpha"));

        ArgumentCaptor<com.mannschaft.app.social.announcement.audience.BroadcastAudienceSpec> spec =
                ArgumentCaptor.forClass(com.mannschaft.app.social.announcement.audience.BroadcastAudienceSpec.class);
        verify(audienceResolver).resolveForBroadcast(eq(USER_ID), eq("ORGANIZATION"), eq(ORG_ID), spec.capture(), any());
        assertThat(spec.getValue().targetTeamSlugs()).containsExactly("t1-alpha");
    }
}
