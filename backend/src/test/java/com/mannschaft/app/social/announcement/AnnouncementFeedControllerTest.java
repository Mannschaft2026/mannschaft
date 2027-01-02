package com.mannschaft.app.social.announcement;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.service.RoleResolver;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.social.announcement.AnnouncementFeedService.AnnouncementFeedItem;
import com.mannschaft.app.social.announcement.AnnouncementFeedService.AnnouncementFeedResult;
import com.mannschaft.app.social.announcement.controller.AnnouncementFeedController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import com.mannschaft.app.circulation.service.CirculationPublicationStatusService;
import com.mannschaft.app.cms.service.BlogPostPublicationStatusService;
import com.mannschaft.app.survey.service.SurveyPublicationStatusService;
import com.mannschaft.app.timeline.service.TimelinePostPublicationStatusService;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.function.Supplier;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.mannschaft.app.common.security.AccessGuard;

/**
 * {@link AnnouncementFeedController} の MockMvc 結合テスト（F02.6）。
 *
 * <p>
 * チームお知らせウィジェット API の全 7 エンドポイントを網羅する。
 * {@code @AutoConfigureMockMvc(addFilters = false)} でセキュリティフィルタを無効化し、
 * SecurityContext に認証情報をセットして動作検証する。
 * </p>
 */
@WebMvcTest(AnnouncementFeedController.class)
@Import({AnnouncementSourcePublicationGuard.class, AnnouncementScopeAccessGate.class})
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("AnnouncementFeedController 結合テスト")
class AnnouncementFeedControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long ANNOUNCEMENT_ID = 100L;
    private static final Long SOURCE_ID = 500L;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AnnouncementFeedService announcementFeedService;

    // GET 一覧取得で閲覧者ロールを解決するために必要（固定 "MEMBER" 撤廃）
    @MockitoBean
    private RoleResolver roleResolver;

    // 一覧のスコープの門（CMP-261206-1822）。門そのものは本物を @Import し（認可型の部品を mock にしない）、
    // 門が問い合わせるチーム／組織ドメインの実在確認と F00 の可視判定だけを差し替える（既定は ACTIVE かつ可視）。
    @MockitoBean
    private TeamService teamService;
    @MockitoBean
    private OrganizationService organizationService;
    @MockitoBean
    private ContentVisibilityChecker contentVisibilityChecker;

    // 既読（単件・read-all）の判定と書き込みの順序づけ（ALIC-1。tx の外で判定してから書く）
    @MockitoBean
    private AnnouncementReadCommandService announcementReadCommandService;

    // 削除・ピン留めの入口 Guard（CMP-261103-0822。帰属・閲覧資格の判定は IT で検証する）
    @MockitoBean
    private AnnouncementScopedFeedVisibilityGuard visibilityGuard;

    // CMP-261218-1643: 書き込みの事前判定と退会者照会はスライス外の部品なので差し替える
    @MockitoBean
    private AnnouncementWritePrecheck writePrecheck;
    @MockitoBean
    private AnnouncementWithdrawnAuthorIds withdrawnAuthorIds;

    // お知らせ化の元コンテンツ公開状態（N9）。入口判定の部品（AnnouncementSourcePublicationGuard）は本物を @Import し、
    // 元ドメインへの問い合わせ（cms・timeline の Service）だけを差し替える（認可型の部品を mock にしない）。
    @MockitoBean
    private BlogPostPublicationStatusService blogPostPublicationStatusService;
    @MockitoBean
    private TimelinePostPublicationStatusService timelinePostPublicationStatusService;
    // アンケート・回覧板の公開状態（CMP-261122-1300）。同じく元ドメインの Service だけを差し替える。
    @MockitoBean
    private SurveyPublicationStatusService surveyPublicationStatusService;
    @MockitoBean
    private CirculationPublicationStatusService circulationPublicationStatusService;
    // 掲示板スレッド→親アンケートの対応（ALIC-1）。同じく元ドメインの Service だけを差し替える。
    @MockitoBean
    private com.mannschaft.app.bulletin.service.BulletinThreadSurveySourceService bulletinThreadSurveySourceService;

    // JwtAuthenticationFilter の依存解決用
    @MockitoBean
    private AuthTokenService authTokenService;

    // F11.3: UserLocaleFilter の依存解決用
    @MockitoBean
    private UserLocaleCache userLocaleCache;

    // F14.1: ProxyInputContextFilter の依存解決用（@WebMvcTest コンテキストで必要）
    @MockitoBean
    private ProxyInputConsentRepository proxyInputConsentRepository;
    @MockitoBean
    private ProxyInputContext proxyInputContext;

    /** @WebMvcTest コンテキスト用: @EnableMethodSecurity 有効化後の SpEL ガード依存解決 */
    @MockitoBean
    private AccessGuard accessGuard;

    @BeforeEach
    void setUpSecurityContext() {
        given(writePrecheck.writeInLiveScope(any(), any()))
                .willAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of());
        SecurityContextHolder.getContext().setAuthentication(auth);
        // スコープの門は既定で通す（ACTIVE かつ可視）。拒否の挙動は AnnouncementScopeAccessGateTest と IT で検証する。
        given(contentVisibilityChecker.canView(any(), any(), any())).willReturn(true);
        // お知らせ化の元（SOURCE_ID のブログ記事）は公開済みとする。非公開の場合は個別のテストで上書きする。
        given(blogPostPublicationStatusService.isPublished(SOURCE_ID)).willReturn(true);
    }

    // ── ヘルパー: テスト用エンティティ生成 ──

    /**
     * テスト用 AnnouncementFeedEntity を生成する。
     */
    private AnnouncementFeedEntity buildAnnouncementEntity(Long id) {
        AnnouncementFeedEntity entity = AnnouncementFeedEntity.builder()
                .scopeType(AnnouncementScopeType.TEAM)
                .scopeId(TEAM_ID)
                .sourceType(AnnouncementSourceType.BLOG_POST)
                .sourceId(SOURCE_ID)
                .authorId(USER_ID)
                .titleCache("テストお知らせタイトル")
                .excerptCache("テスト抜粋テキスト")
                .priority("NORMAL")
                .visibility("MEMBERS_AND_ABOVE")
                .build();
        try {
            java.lang.reflect.Field f = com.mannschaft.app.common.BaseEntity.class.getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new RuntimeException("IDフィールドのセットに失敗しました", e);
        }
        return entity;
    }

    // ═══════════════════════════════════════════════════════════════
    // GET /api/v1/teams/{teamId}/announcements
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("GET /api/v1/teams/{teamId}/announcements — 一覧取得")
    class GetAnnouncementFeed {

        @Test
        @DisplayName("正常系: 200 OK + data/meta が返ること")
        void getAnnouncementFeed_正常系_200() throws Exception {
            // Given
            AnnouncementFeedEntity entity = buildAnnouncementEntity(ANNOUNCEMENT_ID);
            AnnouncementFeedItem item = new AnnouncementFeedItem(entity, false);
            AnnouncementFeedResult result = new AnnouncementFeedResult(
                    List.of(item),
                    null,   // nextCursor なし
                    false,  // hasNext = false
                    1L      // unreadCount
            );
            given(roleResolver.resolveViewerRoleForPreview(USER_ID, "TEAM", TEAM_ID))
                    .willReturn(ViewerRole.MEMBER);
            given(announcementFeedService.getAnnouncementFeed(
                    eq(AnnouncementScopeType.TEAM), eq(TEAM_ID), eq(USER_ID),
                    anyString(), isNull(), anyInt()))
                    .willReturn(result);

            // When / Then
            mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].sourceType").value("BLOG_POST"))
                    .andExpect(jsonPath("$.data[0].sourceId").value(SOURCE_ID))
                    .andExpect(jsonPath("$.meta.hasNext").value(false))
                    .andExpect(jsonPath("$.meta.unreadCount").value(1));
        }

        @Test
        @DisplayName("正常系: データなし時は空配列で 200 OK")
        void getAnnouncementFeed_正常系_空リスト() throws Exception {
            // Given
            AnnouncementFeedResult result = new AnnouncementFeedResult(
                    List.of(), null, false, 0L);
            given(roleResolver.resolveViewerRoleForPreview(USER_ID, "TEAM", TEAM_ID))
                    .willReturn(ViewerRole.MEMBER);
            given(announcementFeedService.getAnnouncementFeed(
                    eq(AnnouncementScopeType.TEAM), eq(TEAM_ID), eq(USER_ID),
                    anyString(), isNull(), anyInt()))
                    .willReturn(result);

            // When / Then
            mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray())
                    .andExpect(jsonPath("$.data.length()").value(0))
                    .andExpect(jsonPath("$.meta.unreadCount").value(0));
        }

        @Test
        @DisplayName("cursor・limit は門の後に数値へ解釈して Service へ渡す（空値は cursor=null・limit=既定 10）")
        void getAnnouncementFeed_cursorとlimitの解釈() throws Exception {
            given(roleResolver.resolveViewerRoleForPreview(USER_ID, "TEAM", TEAM_ID))
                    .willReturn(ViewerRole.MEMBER);
            given(announcementFeedService.getAnnouncementFeed(
                    eq(AnnouncementScopeType.TEAM), eq(TEAM_ID), eq(USER_ID), anyString(), any(), anyInt()))
                    .willReturn(new AnnouncementFeedResult(List.of(), null, false, 0L));

            mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID)
                            .param("cursor", "42").param("limit", "5"))
                    .andExpect(status().isOk());
            verify(announcementFeedService).getAnnouncementFeed(
                    AnnouncementScopeType.TEAM, TEAM_ID, USER_ID, "MEMBER", 42L, 5);

            mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID)
                            .param("cursor", "").param("limit", ""))
                    .andExpect(status().isOk());
            verify(announcementFeedService).getAnnouncementFeed(
                    AnnouncementScopeType.TEAM, TEAM_ID, USER_ID, "MEMBER", null, 10);
        }

        @Test
        @DisplayName("門を通ったチームに非数値の cursor／limit は 400 COMMON_001（従来の型変換エラーと同じ）。Service は呼ばない")
        void getAnnouncementFeed_見えるチームに非数値は400() throws Exception {
            for (String[] param : List.of(new String[] {"cursor", "abc"}, new String[] {"limit", "abc"})) {
                mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID).param(param[0], param[1]))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.code").value("COMMON_001"));
            }
            verify(announcementFeedService, never()).getAnnouncementFeed(any(), any(), any(), any(), any(), anyInt());
        }

        @Test
        @DisplayName("門で拒否されるチームに非数値の cursor／limit を付けても 404 COMMON_005（不在と同じ。解釈は門の後）")
        void getAnnouncementFeed_見えないチームに非数値は404() throws Exception {
            given(contentVisibilityChecker.canView(any(), any(), any())).willReturn(false);
            for (String[] param : List.of(new String[] {"cursor", "abc"}, new String[] {"limit", "abc"})) {
                mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID).param(param[0], param[1]))
                        .andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code").value("COMMON_005"));
            }
            verify(announcementFeedService, never()).getAnnouncementFeed(any(), any(), any(), any(), any(), anyInt());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // POST /api/v1/teams/{teamId}/announcements
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("POST /api/v1/teams/{teamId}/announcements — お知らせ化")
    class CreateAnnouncement {

        @Test
        @DisplayName("異常系: 元が下書き等（公開済みでない）→ 404 ANNOUNCE_006。お知らせ化の Service には進まない（N9）")
        void createAnnouncement_元が非公開_404() throws Exception {
            given(blogPostPublicationStatusService.isPublished(SOURCE_ID)).willReturn(false);

            mockMvc.perform(post("/api/v1/teams/{teamId}/announcements", TEAM_ID)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"sourceType\": \"BLOG_POST\", \"sourceId\": %d}".formatted(SOURCE_ID)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("ANNOUNCE_006"));

            org.mockito.Mockito.verifyNoInteractions(announcementFeedService);
        }

        @Test
        @DisplayName("正常系: 201 Created + sourceType/sourceId が処理されること")
        void createAnnouncement_正常系_201() throws Exception {
            // Given
            AnnouncementFeedEntity entity = buildAnnouncementEntity(ANNOUNCEMENT_ID);
            given(announcementFeedService.createAnnouncement(
                    eq(AnnouncementScopeType.TEAM), eq(TEAM_ID),
                    eq(AnnouncementSourceType.BLOG_POST), eq(SOURCE_ID), eq(USER_ID)))
                    .willReturn(entity);

            String requestBody = """
                    {
                        "sourceType": "BLOG_POST",
                        "sourceId": %d
                    }
                    """.formatted(SOURCE_ID);

            // When / Then
            mockMvc.perform(post("/api/v1/teams/{teamId}/announcements", TEAM_ID)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(requestBody))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.sourceType").value("BLOG_POST"))
                    .andExpect(jsonPath("$.data.sourceId").value(SOURCE_ID));
        }

        @Test
        @DisplayName("異常系: 作成資格なし等の拒否（Service が ANNOUNCE_006 を投げる）→ 404 ANNOUNCE_006（不在と同一。CMP-261202-1137）")
        void createAnnouncement_拒否は不在と同一_404() throws Exception {
            // Given: 案B では権限なし・他スコープ・個人ブログ等の拒否はすべて不在と同じ ANNOUNCE_006 で返る
            //（旧契約「ANNOUNCE_002 → 403」は作成では使わない。ANNOUNCE_002 の 403 対応はピン留め等で引き続き有効）
            willThrow(new BusinessException(AnnouncementErrorCode.ANNOUNCE_006))
                    .given(announcementFeedService)
                    .createAnnouncement(any(), anyLong(), any(), anyLong(), anyLong());

            String requestBody = """
                    {
                        "sourceType": "BLOG_POST",
                        "sourceId": %d
                    }
                    """.formatted(SOURCE_ID);

            mockMvc.perform(post("/api/v1/teams/{teamId}/announcements", TEAM_ID)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(requestBody))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("ANNOUNCE_006"));
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // DELETE /api/v1/teams/{teamId}/announcements/{id}
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("DELETE /api/v1/teams/{teamId}/announcements/{id} — お知らせ解除")
    class DeleteAnnouncement {

        @Test
        @DisplayName("正常系: 204 No Content")
        void deleteAnnouncement_正常系_204() throws Exception {
            // Given
            willDoNothing().given(announcementFeedService)
                    .deleteAnnouncement(eq(ANNOUNCEMENT_ID), eq(USER_ID));

            // When / Then
            mockMvc.perform(delete("/api/v1/teams/{teamId}/announcements/{id}", TEAM_ID, ANNOUNCEMENT_ID))
                    .andExpect(status().isNoContent());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // PATCH /api/v1/teams/{teamId}/announcements/{id}/pin
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("PATCH /api/v1/teams/{teamId}/announcements/{id}/pin — ピン留めトグル")
    class TogglePin {

        @Test
        @DisplayName("正常系: 200 OK + isPinned フラグが返ること")
        void togglePin_正常系_200() throws Exception {
            // Given: ピン留め後のエンティティを返す
            AnnouncementFeedEntity entity = buildAnnouncementEntity(ANNOUNCEMENT_ID);
            entity.markPinned(USER_ID);
            given(announcementFeedService.togglePin(eq(ANNOUNCEMENT_ID), eq(USER_ID)))
                    .willReturn(entity);

            // When / Then
            mockMvc.perform(patch("/api/v1/teams/{teamId}/announcements/{id}/pin", TEAM_ID, ANNOUNCEMENT_ID)
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.isPinned").value(true));
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // POST /api/v1/teams/{teamId}/announcements/{id}/read
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("POST /api/v1/teams/{teamId}/announcements/{id}/read — 既読マーク")
    class MarkAsRead {

        @Test
        @DisplayName("正常系: 200 OK + id と isRead が返ること")
        void markAsRead_正常系_200() throws Exception {
            // Given
            willDoNothing().given(announcementReadCommandService)
                    .markAsRead(eq(AnnouncementScopeType.TEAM), eq(TEAM_ID),
                            eq(ANNOUNCEMENT_ID), eq(USER_ID));

            // When / Then
            mockMvc.perform(post("/api/v1/teams/{teamId}/announcements/{id}/read", TEAM_ID, ANNOUNCEMENT_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(ANNOUNCEMENT_ID))
                    .andExpect(jsonPath("$.data.isRead").value(true));
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // POST /api/v1/teams/{teamId}/announcements/read-all
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("POST /api/v1/teams/{teamId}/announcements/read-all — 全件既読")
    class MarkAllAsRead {

        @Test
        @DisplayName("正常系: 200 OK + 実際に既読化した件数が markedCount に載ること（#2530 ①）")
        void markAllAsRead_正常系_200() throws Exception {
            // Given: 下流が 8 件を既読化し、未読は残っていない
            given(announcementReadCommandService.markAllAsRead(
                    eq(AnnouncementScopeType.TEAM), eq(TEAM_ID), eq(USER_ID)))
                    .willReturn(new AnnouncementReadService.MarkAllReadOutcome(8, false));

            // When / Then: ハードコードの 0 ではなく実件数が返る
            mockMvc.perform(post("/api/v1/teams/{teamId}/announcements/read-all", TEAM_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.markedCount").value(8))
                    .andExpect(jsonPath("$.data.hasMoreUnread").value(false));
        }

        @Test
        @DisplayName("打ち切り時: hasMoreUnread=true と実件数が返り、嘘の 0 件にならない（#2530 ①）")
        void markAllAsRead_打ち切り時は残余を伝える() throws Exception {
            // Given: 防御上限（500 × 20）に到達して未読が残っている
            int limit = AnnouncementReadService.MARK_ALL_BATCH_SIZE
                    * AnnouncementReadService.MARK_ALL_MAX_BATCHES;
            given(announcementReadCommandService.markAllAsRead(
                    eq(AnnouncementScopeType.TEAM), eq(TEAM_ID), eq(USER_ID)))
                    .willReturn(new AnnouncementReadService.MarkAllReadOutcome(limit, true));

            // When / Then
            mockMvc.perform(post("/api/v1/teams/{teamId}/announcements/read-all", TEAM_ID))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.markedCount").value(limit))
                    .andExpect(jsonPath("$.data.hasMoreUnread").value(true));
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 未認証アクセス
    // ═══════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("未認証アクセス — 401 Unauthorized")
    class Unauthorized {

        @Test
        @DisplayName("未認証: SecurityContext をクリアした状態で 401 が返ること")
        void getAnnouncementFeed_未認証_401() throws Exception {
            // Given: SecurityContext をクリア（認証なし）
            SecurityContextHolder.clearContext();

            // When / Then: @PreAuthorize("isAuthenticated()") により 401
            mockMvc.perform(get("/api/v1/teams/{teamId}/announcements", TEAM_ID))
                    .andExpect(status().isUnauthorized());
        }
    }
}
