package com.mannschaft.app.reservation.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.supportaccess.filter.SupportAccessFilter;
import com.mannschaft.app.supportaccess.service.SupportAccessGrantValidator;
import com.mannschaft.app.supportaccess.service.SupportAccessLogRecorder;
import com.mannschaft.app.advertising.campaign.filter.AdPublicEndpointRateLimitFilter;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.security.AccessGuard;
import com.mannschaft.app.config.JwtAuthenticationFilter;
import com.mannschaft.app.config.SecurityConfig;
import com.mannschaft.app.dashboard.DashboardScopeTabRateLimitFilter;
import com.mannschaft.app.event.EventDelegationRateLimitFilter;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.ProxyInputContextFilter;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import com.mannschaft.app.publicview.filter.PublicApiRateLimitFilter;
import com.mannschaft.app.reservation.ReservationErrorCode;
import com.mannschaft.app.reservation.dto.ReservationMenuDeleteResponse;
import com.mannschaft.app.reservation.dto.ReservationMenuResponse;
import com.mannschaft.app.reservation.service.ReservationMenuService;
import com.mannschaft.app.schedule.ScheduleDelegationRateLimitFilter;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 予約メニュー API の認可ゲート・HTTP 契約の実発火テスト
 * （F03.4.1 §8 E-7 の認可部分・E-9 の 404 契約。実フィルタチェーン経由）。
 *
 * <p>{@code ReservationAuthorizationEnforcementTest} と同型の
 * 「SecurityConfig を最小コンテキストで読み込む（DB/Redis/Flyway 不要）」方式。
 * {@code @PreAuthorize("@accessGuard.isScopeAdmin(...)")} が実 HTTP 経路で 403 を返すこと、
 * {@code GlobalExceptionHandler} の個別マッピングで RESERVATION_032 が 404 になることを検証する。</p>
 */
@SpringBootTest(
        classes = ReservationMenuAuthorizationEnforcementTest.MinimalMenuSecurityConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK
)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("予約メニューAPI 認可ゲート・HTTP契約 実発火テスト（E-7 認可 / E-9 404）")
class ReservationMenuAuthorizationEnforcementTest {

    private static final Long TEAM_ID = 10L;
    private static final Long ADMIN_USER_ID = 100L;
    private static final Long MEMBER_USER_ID = 200L;

    private static final String MENUS_PATH = "/api/v1/teams/" + TEAM_ID + "/reservation-menus";

    private static final String VALID_MENU_BODY = "{\"name\":\"カット\",\"durationMinutes\":60}";

    /**
     * SecurityConfig（{@code @EnableMethodSecurity} を内包）＋メニューコントローラ＋
     * GlobalExceptionHandler のみを最小コンテキストで読み込む。
     * {@code ReservationAuthorizationEnforcementTest.MinimalReservationSecurityConfig} と同型。
     */
    @Configuration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            DataSourceTransactionManagerAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            JpaRepositoriesAutoConfiguration.class,
            FlywayAutoConfiguration.class,
            RedisAutoConfiguration.class,
            RedisRepositoriesAutoConfiguration.class
    })
    @Import({
            SecurityConfig.class,
            ReservationMenuController.class,
            GlobalExceptionHandler.class
    })
    static class MinimalMenuSecurityConfig {

        /** SpEL {@code @accessGuard.isScopeAdmin(...)} の解決に必要な実 AccessGuard。 */
        @Bean
        AccessGuard accessGuard(AccessControlService accessControlService) {
            return new AccessGuard(accessControlService, new com.mannschaft.app.common.ScopeContentAccessGate(accessControlService, org.mockito.Mockito.mock(com.mannschaft.app.common.MembersOnlyTeamQuery.class)));
        }

        /**
         * SpEL {@code @reservationManageAccessGate.canManage(...)} の解決に必要な実の予約管理の門（CMP-261225-0240）。
         * 権限の判定は mock の {@link AccessControlService#hasAdminOrPermissionInScope} に委譲し、在籍の絞り込みは
         * 最小 context では「候補を全員在籍とみなす」（在籍の判定は {@code ReservationManagePermissionContractIT} が実 DB で担う）。
         */
        @Bean
        com.mannschaft.app.reservation.service.ReservationManageAccessGate reservationManageAccessGate(
                AccessControlService accessControlService) {
            com.mannschaft.app.common.ScopeContentAccessGate members =
                    org.mockito.Mockito.mock(com.mannschaft.app.common.ScopeContentAccessGate.class);
            org.mockito.Mockito.when(members.filterActiveMemberKindMembers(
                            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(inv -> new java.util.HashSet<Long>(inv.getArgument(1)));
            return new com.mannschaft.app.reservation.service.ReservationManageAccessGate(
                    accessControlService, members);
        }

        // ── SecurityConfig のフィルタチェーンが要求する Filter 群（既存テストと同一） ──

        @Bean
        JwtAuthenticationFilter jwtAuthenticationFilter() {
            return new JwtAuthenticationFilter(org.mockito.Mockito.mock(AuthTokenService.class));
        }

        @Bean
        SupportAccessFilter supportAccessFilter() {
            return new SupportAccessFilter(org.mockito.Mockito.mock(SupportAccessGrantValidator.class),
                    org.mockito.Mockito.mock(SupportAccessLogRecorder.class),
                    org.mockito.Mockito.mock(RoleClaimResolver.class));
        }

        @Bean
        ProxyInputContextFilter proxyInputContextFilter() {
            return new ProxyInputContextFilter(
                    org.mockito.Mockito.mock(ProxyInputConsentRepository.class),
                    org.mockito.Mockito.mock(ProxyInputContext.class),
                    org.mockito.Mockito.mock(ObjectMapper.class),
                    mockGuardianshipSwitchServiceProvider());
        }

        @SuppressWarnings("unchecked")
        private static org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.auth.guardianship.GuardianshipSwitchService>
                mockGuardianshipSwitchServiceProvider() {
            return org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        }

        @Bean
        @SuppressWarnings("unchecked")
        PublicApiRateLimitFilter publicApiRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.auth.service.AuditLogService> auditProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new PublicApiRateLimitFilter(rateLimiterProvider, auditProvider, meterProvider);
        }

        @Bean
        @SuppressWarnings("unchecked")
        AdPublicEndpointRateLimitFilter adPublicEndpointRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new AdPublicEndpointRateLimitFilter(rateLimiterProvider);
        }
        /**
         * F10.8: SecurityConfig が要求する {@link com.mannschaft.app.analytics.filter.PageViewBeaconRateLimitFilter} の
         * 本物インスタンス（判定に使う ValkeyRateLimiter は mock 供給）。既存 AdPublicEndpointRateLimitFilter と同型。
         */
        @Bean
        @SuppressWarnings("unchecked")
        com.mannschaft.app.analytics.filter.PageViewBeaconRateLimitFilter pageViewBeaconRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new com.mannschaft.app.analytics.filter.PageViewBeaconRateLimitFilter(rateLimiterProvider);
        }


        @Bean
        @SuppressWarnings("unchecked")
        ScheduleDelegationRateLimitFilter scheduleDelegationRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new ScheduleDelegationRateLimitFilter(rateLimiterProvider);
        }

        @Bean
        @SuppressWarnings("unchecked")
        EventDelegationRateLimitFilter eventDelegationRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new EventDelegationRateLimitFilter(rateLimiterProvider);
        }

        @Bean
        @SuppressWarnings("unchecked")
        DashboardScopeTabRateLimitFilter dashboardScopeTabRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new DashboardScopeTabRateLimitFilter(rateLimiterProvider);
        }

        @Bean
        @SuppressWarnings("unchecked")
        com.mannschaft.app.village.VillageAffinityRateLimitFilter villageAffinityRateLimitFilter() {
            org.springframework.beans.factory.ObjectProvider<com.mannschaft.app.common.ratelimit.ValkeyRateLimiter> rateLimiterProvider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            return new com.mannschaft.app.village.VillageAffinityRateLimitFilter(rateLimiterProvider);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AccessControlService accessControlService;

    @MockitoBean
    private ReservationMenuService menuService;

    @MockitoBean
    private ScopeLifecycleLockService scopeLifecycleLockService;

    @MockitoBean
    private TeamWaiverScopeLifecycleQuery teamLifecycleQuery;

    @MockitoBean
    private AuditLogService auditLogService;

    /** ProxyInputContextFilter 依存の JPA ロード防止（既存テストと同様）。 */
    @MockitoBean
    @SuppressWarnings("unused")
    private ProxyInputConsentRepository proxyInputConsentRepository;

    private void stubNonAdmin(Long userId) {
        given(accessControlService.isSystemAdmin(userId)).willReturn(false);
        given(accessControlService.isAdminOrAbove(userId, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.hasAdminOrPermissionInScope(userId, TEAM_ID, "TEAM", "MANAGE_RESERVATIONS")).willReturn(false);
    }

    private void stubAdmin(Long userId) {
        given(scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, TEAM_ID)).willReturn(7L);
        given(teamLifecycleQuery.readCommittedState(TEAM_ID)).willReturn(Optional.of(new ScopeClosureState(false, 7L)));
        given(accessControlService.isSystemAdmin(userId)).willReturn(false);
        given(accessControlService.isAdminOrAbove(userId, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.hasAdminOrPermissionInScope(userId, TEAM_ID, "TEAM", "MANAGE_RESERVATIONS")).willReturn(true);
    }

    private ReservationMenuResponse sampleMenuResponse() {
        return ReservationMenuResponse.builder()
                .id(UUID.randomUUID())
                .name("カット")
                .durationMinutes(60)
                .requiredSlotCount(2)
                .displayOrder(1)
                .isActive(true)
                .lineIds(List.of())
                .createdAt(LocalDateTime.now())
                .build();
    }

    // ── E-7: 管理系は非 ADMIN で 403（@PreAuthorize 実発火）──────

    @Test
    @WithMockUser(username = "200", roles = "MEMBER")
    @DisplayName("E-7: MEMBER が POST /reservation-menus → 403（管理者ゲート発火）")
    void member_createMenu_forbidden() throws Exception {
        stubNonAdmin(MEMBER_USER_ID);

        mockMvc.perform(post(MENUS_PATH)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_MENU_BODY))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "200", roles = "MEMBER")
    @DisplayName("E-7: MEMBER が PATCH /reservation-menus/{menuId} → 403")
    void member_updateMenu_forbidden() throws Exception {
        stubNonAdmin(MEMBER_USER_ID);

        mockMvc.perform(patch(MENUS_PATH + "/" + UUID.randomUUID())
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"新名称\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(username = "200", roles = "MEMBER")
    @DisplayName("E-7: MEMBER が DELETE /reservation-menus/{menuId} → 403")
    void member_deleteMenu_forbidden() throws Exception {
        stubNonAdmin(MEMBER_USER_ID);

        mockMvc.perform(delete(MENUS_PATH + "/" + UUID.randomUUID())
                        .with(csrf()))
                .andExpect(status().isForbidden());
    }

    // ── E-7: 未認証は 401 ───────────────────────────────────────

    @Test
    @DisplayName("E-7: 未認証の GET /reservation-menus → 401")
    void anonymous_listMenus_unauthorized() throws Exception {
        mockMvc.perform(get(MENUS_PATH))
                .andExpect(status().isUnauthorized());
    }

    // ── ADMIN は認可通過（2xx）──────────────────────────────────

    @Test
    @WithMockUser(username = "100", roles = "MEMBER")
    @DisplayName("E-1/E-7: ADMIN（isScopeAdmin=true）が POST → 201・requiredSlotCount/lineIds を含む契約形")
    void admin_createMenu_created() throws Exception {
        stubAdmin(ADMIN_USER_ID);
        ReservationMenuResponse created = sampleMenuResponse();
        given(menuService.createMenu(eq(TEAM_ID), any(), eq(ADMIN_USER_ID), eq(7L))).willReturn(created);

        mockMvc.perform(post(MENUS_PATH)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_MENU_BODY))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.requiredSlotCount").value(2))
                .andExpect(jsonPath("$.data.lineIds").isArray());
        verify(auditLogService).record("RESERVATION_MENU_CREATED", ADMIN_USER_ID, null, TEAM_ID,
                null, null, null, null, "{\"menuId\":\"" + created.getId() + "\"}");
    }

    @Test
    @WithMockUser(username = "100", roles = "MEMBER")
    @DisplayName("E-7: ADMIN の GET → 200（view ゲートは Service 層委譲・@PreAuthorize なし）")
    void admin_listMenus_ok() throws Exception {
        given(menuService.listMenus(eq(TEAM_ID), anyLong(), org.mockito.ArgumentMatchers.anyBoolean()))
                .willReturn(List.of(sampleMenuResponse()));

        mockMvc.perform(get(MENUS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("カット"));
    }

    @Test
    @WithMockUser(username = "100", roles = "MEMBER")
    @DisplayName("E-7: 予約メニューの論理削除成功後に監査ログを記録する")
    void admin_deleteMenu_recordsAudit() throws Exception {
        stubAdmin(ADMIN_USER_ID);
        UUID menuId = UUID.randomUUID();
        given(menuService.deleteMenu(TEAM_ID, menuId, 7L))
                .willReturn(ReservationMenuDeleteResponse.builder().id(menuId).deletedAt(LocalDateTime.now()).build());

        mockMvc.perform(delete(MENUS_PATH + "/" + menuId).with(csrf()))
                .andExpect(status().isOk());
        verify(auditLogService).record("RESERVATION_MENU_DELETED", ADMIN_USER_ID, null, TEAM_ID,
                null, null, null, null, "{\"menuId\":\"" + menuId + "\"}");
    }

    // ── E-9: RESERVATION_032 は HTTP 404 に個別マッピングされる ──

    @Test
    @WithMockUser(username = "100", roles = "MEMBER")
    @DisplayName("E-9: 不存在メニューへの PATCH → 404（RESERVATION_032 個別マッピング・存在秘匿）")
    void admin_updateMissingMenu_notFound() throws Exception {
        stubAdmin(ADMIN_USER_ID);
        given(menuService.updateMenu(eq(TEAM_ID), any(UUID.class), any(), eq(7L)))
                .willThrow(new BusinessException(ReservationErrorCode.MENU_NOT_FOUND));

        mockMvc.perform(patch(MENUS_PATH + "/" + UUID.randomUUID())
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(username = "100", roles = "MEMBER")
    @DisplayName("E-9: 不存在メニューへの DELETE → 404（RESERVATION_032 個別マッピング）")
    void admin_deleteMissingMenu_notFound() throws Exception {
        stubAdmin(ADMIN_USER_ID);
        given(menuService.deleteMenu(eq(TEAM_ID), any(UUID.class), eq(7L)))
                .willThrow(new BusinessException(ReservationErrorCode.MENU_NOT_FOUND));

        mockMvc.perform(delete(MENUS_PATH + "/" + UUID.randomUUID())
                        .with(csrf()))
                .andExpect(status().isNotFound());
    }
}
