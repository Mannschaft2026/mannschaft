package com.mannschaft.app.config;

import com.mannschaft.app.admin.filter.MaintenanceModeFilter;
import com.mannschaft.app.activity.ActivityStatsRateLimitFilter;
import com.mannschaft.app.advertising.campaign.filter.AdPublicEndpointRateLimitFilter;
import com.mannschaft.app.analytics.filter.PageViewBeaconRateLimitFilter;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.i18n.EarlyErrorResponseWriter;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.dashboard.DashboardScopeTabRateLimitFilter;
import com.mannschaft.app.event.EventDelegationRateLimitFilter;
import com.mannschaft.app.proxy.ProxyInputContextFilter;
import com.mannschaft.app.supportaccess.filter.SupportAccessFilter;
import com.mannschaft.app.publicview.filter.PublicApiRateLimitFilter;
import com.mannschaft.app.recruitment.filter.MarketMutationRateLimitFilter;
import com.mannschaft.app.schedule.ScheduleDelegationRateLimitFilter;
import com.mannschaft.app.village.VillageAffinityRateLimitFilter;
import com.mannschaft.app.village.VillageInvitationAcceptRateLimitFilter;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.CorsFilter;

/**
 * セキュリティ設定。JwtAuthenticationFilter を UsernamePasswordAuthenticationFilter の前に挿入し、
 * Bearer トークンによるステートレス認証を実現する。
 * ProxyInputContextFilter は JwtAuthenticationFilter の直後、SupportAccessFilter（F10.9）はその次に実行される。
 *
 * <p>{@code @EnableMethodSecurity(prePostEnabled = true)} により {@code @PreAuthorize} /
 * {@code @PostAuthorize} が有効化される（認可基盤根治 Phase 3）。</p>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true)
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    /**
     * F01.9 保護者同意ゲート。横断フィルタは {@link ObjectProvider} で遅延解決する（正道）。
     * SecurityConfig を最小構成で組むスライステスト（{@code MinimalActuatorTestConfig} 等）は
     * このフィルタの Bean を供給しないため、必須コンストラクタ依存にすると context ロードが失敗する。
     * Provider にすることで Bean 不在（getIfAvailable()==null）でも context が成立し、
     * 本番・フル @SpringBootTest（@Component により Bean 生成済み）では従来どおりゲートが有効になる。
     * 既存の {@code PublicApiRateLimitFilter} 等が {@code ObjectProvider<ValkeyRateLimiter>} で
     * 弱結合化しているのと同じ、コードベース内で実証済みのパターンに合わせる。
     */
    private final ObjectProvider<ParentalConsentGateFilter> parentalConsentGateFilterProvider;
    private final ProxyInputContextFilter proxyInputContextFilter;
    private final SupportAccessFilter supportAccessFilter;
    private final PublicApiRateLimitFilter publicApiRateLimitFilter;
    private final AdPublicEndpointRateLimitFilter adPublicEndpointRateLimitFilter;
    private final PageViewBeaconRateLimitFilter pageViewBeaconRateLimitFilter;
    private final ScheduleDelegationRateLimitFilter scheduleDelegationRateLimitFilter;
    private final EventDelegationRateLimitFilter eventDelegationRateLimitFilter;
    private final DashboardScopeTabRateLimitFilter dashboardScopeTabRateLimitFilter;
    private final VillageAffinityRateLimitFilter villageAffinityRateLimitFilter;
    private final ObjectProvider<MarketMutationRateLimitFilter> marketMutationRateLimitFilterProvider;
    /** 活動統計の集計 API（毎分30件/ユーザー）。縮小構成では不在になり得るため遅延解決。 */
    private final ObjectProvider<ActivityStatsRateLimitFilter> activityStatsRateLimitFilterProvider;
    /** 早期拒否（403 COMMON_002）の訳付き応答部品（CMP-261113-1507。縮小構成では不在になり得るため遅延解決）。 */
    private final ObjectProvider<EarlyErrorResponseWriter> earlyErrorResponseWriterProvider;
    /** F10.1 メンテナンスモードの遮断。縮小構成では Bean が無いため遅延解決する。 */
    private final ObjectProvider<MaintenanceModeFilter> maintenanceModeFilterProvider;

    /**
     * F10.9 サポート閲覧: SupportAccessFilter の @Component によるサーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させ、
     * JWT 認証後に確定した SecurityContext（運営者の ROLE_SYSTEM_ADMIN）を検証してから本人の認証へ作り直す。
     */
    @Bean
    public FilterRegistrationBean<SupportAccessFilter> supportAccessFilterRegistration() {
        FilterRegistrationBean<SupportAccessFilter> registration =
                new FilterRegistrationBean<>(supportAccessFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * ProxyInputContextFilter の @Component によるサーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させる。
     */
    @Bean
    public FilterRegistrationBean<ProxyInputContextFilter> proxyInputContextFilterRegistration() {
        FilterRegistrationBean<ProxyInputContextFilter> registration =
                new FilterRegistrationBean<>(proxyInputContextFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F19.1 Phase 1: {@link PublicApiRateLimitFilter} の @Component による
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterBefore）のみで動作させる。
     *
     * <p>クラス遷移履歴:</p>
     * <ul>
     *   <li>F15.4 Phase 1: {@code OrganizationTeamSearchRateLimitFilter}</li>
     *   <li>F15.4 Phase 5-α: {@code PublicTeamApiRateLimitFilter}（リネーム + 店舗詳細追加）</li>
     *   <li>F19.1 Phase 1: {@link PublicApiRateLimitFilter}（リネーム + organizations/posts/events 拡張）</li>
     * </ul>
     */
    @Bean
    public FilterRegistrationBean<PublicApiRateLimitFilter>
            publicApiRateLimitFilterRegistration() {
        FilterRegistrationBean<PublicApiRateLimitFilter> registration =
                new FilterRegistrationBean<>(publicApiRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F09.17 Phase 11-b: AdPublicEndpointRateLimitFilter の @Component 由来の
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterBefore）のみで動作させる。
     */
    @Bean
    public FilterRegistrationBean<AdPublicEndpointRateLimitFilter>
            adPublicEndpointRateLimitFilterRegistration() {
        FilterRegistrationBean<AdPublicEndpointRateLimitFilter> registration =
                new FilterRegistrationBean<>(adPublicEndpointRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F10.8 計測ビーコン: PageViewBeaconRateLimitFilter の @Component 由来の
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterBefore）のみで動作させる。
     */
    @Bean
    public FilterRegistrationBean<PageViewBeaconRateLimitFilter>
            pageViewBeaconRateLimitFilterRegistration() {
        FilterRegistrationBean<PageViewBeaconRateLimitFilter> registration =
                new FilterRegistrationBean<>(pageViewBeaconRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F03.10 第三陣: {@link ScheduleDelegationRateLimitFilter} の @Component による
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させ、
     * JWT 認証後の確定した SecurityContext から userId を解決できるようにする。
     */
    @Bean
    public FilterRegistrationBean<ScheduleDelegationRateLimitFilter>
            scheduleDelegationRateLimitFilterRegistration() {
        FilterRegistrationBean<ScheduleDelegationRateLimitFilter> registration =
                new FilterRegistrationBean<>(scheduleDelegationRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F03.10 第三陣: {@link EventDelegationRateLimitFilter} の @Component による
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させる。
     */
    @Bean
    public FilterRegistrationBean<EventDelegationRateLimitFilter>
            eventDelegationRateLimitFilterRegistration() {
        FilterRegistrationBean<EventDelegationRateLimitFilter> registration =
                new FilterRegistrationBean<>(eventDelegationRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F22.1: {@link DashboardScopeTabRateLimitFilter} の @Component による
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させ、
     * JWT 認証後の確定した SecurityContext から userId を解決できるようにする。
     */
    @Bean
    public FilterRegistrationBean<DashboardScopeTabRateLimitFilter>
            dashboardScopeTabRateLimitFilterRegistration() {
        FilterRegistrationBean<DashboardScopeTabRateLimitFilter> registration =
                new FilterRegistrationBean<>(dashboardScopeTabRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F17.2 ⑤相性表示: {@link VillageAffinityRateLimitFilter} の @Component による
     * サーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させ、
     * JWT 認証後の確定した SecurityContext から userId を解決できるようにする（キー=userId+villageId・§8.4）。
     */
    @Bean
    public FilterRegistrationBean<VillageAffinityRateLimitFilter>
            villageAffinityRateLimitFilterRegistration() {
        FilterRegistrationBean<VillageAffinityRateLimitFilter> registration =
                new FilterRegistrationBean<>(villageAffinityRateLimitFilter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * 村招待の受諾レートリミット（依頼書 §5.5・10req/分/ユーザー）。
     *
     * <p>本フィルタだけ {@code @Component} ではなくここで Bean 定義する。@Component にすると、
     * SecurityConfig を取り込む多数のスライステストが個別にこのフィルタの Bean を用意しない限り
     * コンテキストロードに失敗するため（既存フィルタ群で実際に起きている）。
     * ここで定義すれば SecurityConfig を取り込んだ時点で必ず供給され、テスト側の追随が要らない。</p>
     */
    @Bean
    public VillageInvitationAcceptRateLimitFilter villageInvitationAcceptRateLimitFilter(
            ObjectProvider<ValkeyRateLimiter> rateLimiterProvider) {
        return new VillageInvitationAcceptRateLimitFilter(rateLimiterProvider);
    }

    /**
     * {@link VillageInvitationAcceptRateLimitFilter} のサーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させ、
     * JWT 認証後の確定した SecurityContext から userId を解決できるようにする。
     */
    @Bean
    public FilterRegistrationBean<VillageInvitationAcceptRateLimitFilter>
            villageInvitationAcceptRateLimitFilterRegistration(
                    VillageInvitationAcceptRateLimitFilter filter) {
        FilterRegistrationBean<VillageInvitationAcceptRateLimitFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @ConditionalOnBean(MarketMutationRateLimitFilter.class)
    public FilterRegistrationBean<MarketMutationRateLimitFilter>
            marketMutationRateLimitFilterRegistration(MarketMutationRateLimitFilter filter) {
        FilterRegistrationBean<MarketMutationRateLimitFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * 活動統計 {@link ActivityStatsRateLimitFilter} の @Component によるサーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（addFilterAfter）のみで動作させ、JWT 認証後の userId でユーザー別に制限する。
     */
    @Bean
    @ConditionalOnBean(ActivityStatsRateLimitFilter.class)
    public FilterRegistrationBean<ActivityStatsRateLimitFilter>
            activityStatsRateLimitFilterRegistration(ActivityStatsRateLimitFilter filter) {
        FilterRegistrationBean<ActivityStatsRateLimitFilter> registration =
                new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * F10.1: {@link MaintenanceModeFilter} の @Component によるサーブレットフィルター自動登録を無効化。
     * Spring Security フィルターチェーン経由（CORS の直後）のみで動作させる。
     */
    @Bean
    @ConditionalOnBean(MaintenanceModeFilter.class)
    public FilterRegistrationBean<MaintenanceModeFilter> maintenanceModeFilterRegistration(
            MaintenanceModeFilter filter) {
        FilterRegistrationBean<MaintenanceModeFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            VillageInvitationAcceptRateLimitFilter villageInvitationAcceptRateLimitFilter)
            throws Exception {
        http
            .cors(Customizer.withDefaults())
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session
                .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // CORS プリフライトリクエストは認証不要
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                // Swagger UI・OpenAPI ドキュメント
                .requestMatchers(
                    "/swagger-ui/**",
                    "/swagger-ui.html",
                    "/v3/api-docs/**"
                ).permitAll()
                // ヘルスチェック（匿名公開）
                .requestMatchers(EndpointRequest.to(HealthEndpoint.class)).permitAll()
                // F10.5 Phase 10-α: それ以外の Actuator エンドポイントは SYSTEM_ADMIN 限定
                // info / metrics / prometheus / caches / threaddump / loggers が対象
                // 認可基盤完全根治 Phase 1（docs/security/03_role_authority_model.md §3.2）:
                // 発行時に RoleClaimResolver が user_roles から SYSTEM_ADMIN を判定して roles に載せ、
                // JwtAuthenticationFilter がそれを "ROLE_SYSTEM_ADMIN" authority へ変換するため hasRole を使用
                .requestMatchers(EndpointRequest.toAnyEndpoint().excluding(HealthEndpoint.class))
                    .hasRole("SYSTEM_ADMIN")
                // 認証不要エンドポイント（auth 系）
                .requestMatchers(
                    "/api/v1/auth/login",
                    "/api/v1/auth/register",
                    "/api/v1/auth/refresh",
                    "/api/v1/auth/password-reset/**",
                    // メール認証（登録直後は未ログインのため未認証到達が必須。トークンは
                    // EmailVerificationTokenEntity のワンタイム capability で検証。password-reset/** と同型）
                    "/api/v1/auth/verify-email",
                    "/api/v1/auth/verify-email/resend",
                    "/api/v1/auth/oauth/**",
                    // 2FA ログインフロー（MFA セッショントークンで認証するため既存セッション不要）
                    "/api/v1/auth/2fa/validate",
                    "/api/v1/auth/2fa/recovery/request",
                    "/api/v1/auth/2fa/recovery/confirm",
                    // CMP-261012-0910: ログイン時のメールOTP 送信（MFA セッショントークンを本文で受ける）。
                    // レート制限は Service 層の AuthTokenService.checkRateLimit（IP・セッション・ユーザー単位）。
                    "/api/v1/auth/2fa/email/send",
                    // WebAuthn パスキーログイン（第一要素として未認証で呼ばれるため公開必須）
                    "/api/v1/auth/webauthn/login/begin",
                    "/api/v1/auth/webauthn/login/complete"
                ).permitAll()
                // F11.3 UI i18n: 対応言語一覧（認証不要）
                .requestMatchers("/api/i18n/**").permitAll()
                // F02.10 §391 郵便番号検証ポリシー（認証不要・register 画面が未ログインで参照）
                // フォーマット規則のみで機微情報なし。FE の単一真実源。
                // 公開網漏れ是正: PublicApiRateLimitFilter の MISC_LOW zone（30/min/IP）でレート制限あり。
                .requestMatchers(HttpMethod.GET, "/api/v1/postal-code/policies").permitAll()
                // F10.8 アクセス解析 計測ビーコン（未認証ゲスト計測を許可・IP レート制限あり）。
                // これが無いと Spring Security 既定 authenticated() で未ログイン POST が 401 になる（AC-02）。
                .requestMatchers(HttpMethod.POST, "/api/v1/page-views").permitAll()
                // F12.5 フロントエンドエラー追跡（認証不要）
                .requestMatchers(HttpMethod.POST, "/api/v1/error-reports").permitAll()
                // 公開網漏れ是正: PublicApiRateLimitFilter の MISC_LOW zone（30/min/IP）でレート制限あり。
                .requestMatchers(HttpMethod.GET, "/api/v1/active-incidents").permitAll()
                // CSP 違反レポート受信（ブラウザ自動送信のため認証不要）。
                // 公開網漏れ是正: PublicApiRateLimitFilter の WEBHOOK zone（120/min/IP）でレート制限あり。
                .requestMatchers(HttpMethod.POST, "/api/v1/security/csp-reports").permitAll()
                // F02.12 Phase 4: Google Calendar Webhook 受信（Google からの外部コールバック・認証不要）
                // トークン検証は GoogleCalendarWebhookService 内で行う（定数時間比較 + DB 照合）。
                // 公開網漏れ是正: PublicApiRateLimitFilter の WEBHOOK zone（120/min/IP）でレート制限あり。
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/google-calendar").permitAll()
                // F10.6 Phase 10-γ-③-a: SSR エラー受信（認証不要。コントローラーが内部トークンで検証）。
                // 公開網漏れ是正: PublicApiRateLimitFilter の WEBHOOK zone（120/min/IP）でレート制限あり。
                .requestMatchers(HttpMethod.POST, "/api/internal/ssr-logs").permitAll()
                // F04.8 連絡先招待プレビュー（認証不要）。
                // 公開網漏れ是正: PublicApiRateLimitFilter の MISC_LOW zone（30/min/IP）でレート制限あり。
                .requestMatchers(HttpMethod.GET, "/api/v1/contact-invite/*").permitAll()
                // F15.4 組織内チーム（店舗）検索（認証不要・レート制限あり）
                .requestMatchers(HttpMethod.GET, "/api/v1/organizations/*/teams/search").permitAll()
                // F15.4 公開検索の地域絞り込み用マスタ。全利用者共通・読み取り専用の2経路だけを公開し、
                // PublicApiRateLimitFilter の MISC_LOW zone（30/min/IP）でレート制限する。
                .requestMatchers(HttpMethod.GET, "/api/v1/master/prefectures").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/master/prefectures/*/cities").permitAll()
                // F19.1 Phase 3 SEO: sitemap.xml / robots.txt（認証不要）
                // 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §9.2 / §9.3
                .requestMatchers(HttpMethod.GET, "/sitemap.xml", "/robots.txt").permitAll()
                .requestMatchers(HttpMethod.GET, "/sitemap-*.xml").permitAll()
                // F19.1 Phase 1 公開ページ API（認証不要・レート制限あり）。
                // F15.4 Phase 5-α `/api/v1/public/teams/*` も本 F19.1 規約に統合・置換した。
                // 設計書 §7.4: パターンは `*`（1 階層厳格）で限定。`/**`（再帰）は使わない。
                // IDOR 防止と整合（F15.4 Phase 5 §4.2 / F19.1 §17.8 案 B 統合）。
                // F08.7.1 / 04 リーグ単位ファイル置き場: 大会・ディビジョンフォルダ一覧 GET は
                // 公開トグル ON のスペースで未ログインでも閲覧可（read-only）。非公開スコープは
                // Service 層の checkView が 403 を返す（多層防御）。POST（作成）は
                // .anyRequest().authenticated() ＋ Service 層 checkPost で認証＋認可必須。
                // 設計書: docs/features/F08.7.1_tournament_extensions/04_file_storage.md §3 / §5
                // 公開網漏れ是正: PublicApiRateLimitFilter の TOURNAMENT_LIST zone（60/min/IP・200/min/user）
                // でレート制限あり。
                .requestMatchers(HttpMethod.GET, "/api/v1/tournaments/*/folders").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/tournaments/*/divisions/*/folders").permitAll()
                // F05.5 PR-D: 公開ファイルリンク（Google Drive 風・未認証可）。
                // トークンが capability。access=メタ / download-url=DL URL 発行。POST のみ permitAll。
                // 設計書 §7.4 IDOR 規約どおり `*`（1 階層厳格）で限定・`/**`（再帰）は使わない。
                // is_active / expires_at / password / download_allowed / download_disabled の各検証は
                // Service 層（SharedFileLinkService / SharedFolderQueryService）で必ず通す（多層防御）。
                // トークン総当りは PublicApiRateLimitFilter で公開 file-links バケットとしてレート制限する。
                .requestMatchers(HttpMethod.POST, "/api/v1/public/file-links/*/access").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/public/file-links/*/download-url").permitAll()
                // F20.1: 公開価格はこの exact GET だけを未認証公開する。その他のmethodはdeny-by-defaultで認証必須。
                // PublicApiRateLimitFilter の PUBLIC_BILLING zone（認証状態によらず60/min/IP）で総当りを抑止する。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/billing/plans").permitAll()
                // CMP-261202-1736: ブログ記事のプレビュー閲覧（外部レビュワー向け・未認証可）。トークンが capability。
                // このパスに限って permitAll（`*` は 1 階層厳格、`/**` は使わない）。ハッシュ照合・期限・状態・スコープの検証は
                // BlogPreviewQueryService で必ず通し、外れたら一律 404 CMS_001。総当りは PublicApiRateLimitFilter の
                // PUBLIC_API zone（60/min/IP・200/min/user）で抑止する。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/blog-posts/preview/*").permitAll()
                // 先行リリース A4-1: 範囲外ページの閉鎖状態を未ログイン（SSR 含む）で読む exact GET。
                // 返すのは匿名許可リストのキーの開閉のみ（PublicFeatureFlagController）。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/feature-flags").permitAll()
                // F10.1 メンテナンスの状態と予告（未ログイン・SSR を含む画面が読む exact GET。内部 ID・作成者は返さない）。
                // PublicApiRateLimitFilter の MAINTENANCE_STATUS zone（300/min/IP・120/min/user）でレート制限あり。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/maintenance-status").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/posts").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/posts/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/events").permitAll()
                // F19.1 Phase 7: タイムライン投稿公開 API（認証不要・レート制限あり）
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/timeline-posts").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/posts").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/posts/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/events").permitAll()
                // F19.1 Phase 7: 組織タイムライン投稿公開 API（認証不要・レート制限あり）
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/timeline-posts").permitAll()
                // F06.4 公開活動記録 API（認証不要・レート制限あり）。
                // 未ログインの閲覧（保護者候補・スポンサー・検索エンジン）が機能要件そのもの。
                // 安全性は ActivityPublicController / PublicActivityQueryService が担保する:
                //   親スコープが PUBLIC かつ 記録が visibility=PUBLIC && status=PUBLISHED のみ 200。
                //   それ以外（不在 / 非公開 / 下書き / 削除済み / 親非公開 / スコープ詐称）は一律 404 で存在秘匿。
                //   返却は公開専用 DTO の 8 項目のみ（作成者 ID・入力値・添付・開催場所は含めない）。
                // レート制限は PublicApiRateLimitFilter の PUBLIC_API バケット（60/min/IP・200/min/user）。
                // 設計書 §7.4 の IDOR 規約どおり `*`（1 階層厳格）で限定し `/**`（再帰）は使わない。
                // 書込（POST/PUT/PATCH/DELETE）は permitAll しない（deny-by-default の authenticated() に落とす）。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/activities/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/activities").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/activities/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/activities").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/activities/*").permitAll()
                // F08.7 項目① 公開大会参照 API（認証不要）。
                // PublicTournamentController（公開組織かつ visibility=PUBLIC・公開状態のみ
                // PublicTournamentQueryService#verifyPublicAccess で 404 ガード）と
                // EmbedController（埋め込みウィジェット・未ログイン前提）の全 GET パスを permitAll する。
                // これを怠ると deny-by-default の .anyRequest().authenticated() が未認証を 401 で弾き、
                // PUBLIC 大会が未ログイン者に見えない（PUBLIC=誰でも閲覧の約束違反）+ viewer=null 名前解決経路が
                // production で dead code になる。
                // 設計書 §7.4 / F19.1 §17.8 案 B 統合の流儀どおり、IDOR 防止のため `*`（1 階層厳格）で限定。
                // `/**`（再帰）は使わず、POST/PATCH/DELETE（書込）は permitAll しない。
                // 非 PUBLIC 大会は Service 層 canView(TOURNAMENT, tId, null) が PUBLIC のみ true のため 404 で隠蔽。
                // 設計書: docs/features/F08.7_tournament_league.md（順位UI 項目①）
                // 公開網漏れ是正: 一覧・詳細は PublicApiRateLimitFilter の TOURNAMENT_LIST zone
                // （60/min/IP・200/min/user）、順位表/マトリクス/ランキング/組み合わせ表は
                // 重い集計のため独立した TOURNAMENT_AGGREGATE zone（20/min/IP・80/min/user）でレート制限あり。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/tournaments").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/tournaments/*").permitAll()
                // CMP-261216-1827: 公開大会ページ用の部門一覧・参加チーム一覧・節ごとの結果（認証側 org API は変えない）。
                // 部門・参加チームは TOURNAMENT_LIST zone、節（試合をまとめて返す）は TOURNAMENT_AGGREGATE zone。
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/divisions").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/divisions/*/participants").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/divisions/*/matchdays").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/divisions/*/standings").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/divisions/*/matrix").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/rankings/*").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/public/organizations/*/tournaments/*/bracket").permitAll()
                // F08.7 項目① 埋め込みウィジェット（EmbedController・未ログイン前提）。
                // 公開網漏れ是正: TOURNAMENT_AGGREGATE zone を共有してレート制限あり。
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/embed/organizations/*/tournaments/*/standings/*").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/embed/organizations/*/tournaments/*/bracket").permitAll()
                .requestMatchers(HttpMethod.GET,
                    "/api/v1/embed/organizations/*/tournaments/*/rankings/*").permitAll()
                // F21.1 §5.5 公開FAQ API（認証不要・レート制限あり）
                // 設計書: docs/features/F21.1_geo_optimization.md §5.5.6
                // IDOR 防止のため `*`（1 階層厳格）で限定。回答済み FAQ のみ返す。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/*/faqs").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/*/faqs").permitAll()
                // F19.1 Phase 4 公開チーム・組織検索 API（認証不要・レート制限あり）
                // 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §7.x Phase 4
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/search").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/search").permitAll()
                // F01.2 §5.9.5 slug 解決（旧slug→新slug 301判定・認証不要・レート制限あり）
                // ブックマーク／被リンクされた旧URLの 301 リダイレクト判定に未ログインで到達可能にする。
                // 実データは返さず canonicalSlug のみ（スコープ漏洩防止）。設計書 §5.9.5
                .requestMatchers(HttpMethod.GET, "/api/v1/public/teams/slug-resolve").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/organizations/slug-resolve").permitAll()
                // F22.1 市（Market）公開閲覧 API（認証不要・レート制限あり・PII抑制）
                // 設計書: docs/features/F22.1_market/04_security.md §1.6
                // これを怠ると deny-by-default 反転時に市の公開検索/詳細が 401 で死ぬ。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/market/listings").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/market/listings/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/market/regions").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/market/summary").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/market/categories").permitAll()
                // 早馬: ランディングページ公開統計 API（認証不要）。
                // PublicStatsController が「認証不要エンドポイント」と明記しているにもかかわらず
                // permitAll 登録漏れで 401 になっていた（未ログイン訪問者がトップページで /login へ
                // 強制遷移させられる致命的バグ。useApi.ts の 401 ハンドラが原因を増幅）。根治登録。
                .requestMatchers(HttpMethod.GET, "/api/v1/public/stats").permitAll()
                // F19.1 Phase 6 公開ユーザープロフィール API（認証不要・レート制限あり）
                // 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6.6 Phase 6
                .requestMatchers(HttpMethod.GET, "/api/v1/public/users/*").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/public/users/*/posts").permitAll()
                // F19.1 Phase 6-B 公開投稿コメント一覧 GET（認証不要・レート制限あり）
                // POST（投稿）/ DELETE（削除）は認証必須（deny-by-default の anyRequest().authenticated() + JwtFilter が制御）
                // 設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6.7 Phase 6-B
                .requestMatchers(HttpMethod.GET, "/api/v1/public/blog-posts/*/comments").permitAll()
                // F09.7 クリック計測（認証不要・未ログインユーザーのクリックにも対応）
                // 公開網漏れ是正: AdPublicEndpointRateLimitFilter の ad-public:click zone
                // （60/min/IP）でレート制限済み（旧 TODO を解消）。
                .requestMatchers(HttpMethod.POST, "/api/v1/ads/*/click").permitAll()
                // F09.17 Phase 11-b 広告 unsubscribe / 開封ピクセル（認証不要・IP レート制限あり）
                .requestMatchers(HttpMethod.GET, "/api/v1/ads/unsubscribe").permitAll()
                // F09.17 残課題 4 公開 unsubscribe SPA POST（認証不要）
                .requestMatchers(HttpMethod.POST, "/api/v1/ads/unsubscribe").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/ads/pixels/open").permitAll()
                // F01.9 保護者同意 API（保護者がメールリンクから直接アクセスする承認・否認）。
                // 公開網漏れ是正: トークン総当り対策として ParentalConsentService が
                // AuthTokenService.checkRateLimit で IP 単位 10 回/時のレートリミットを通す
                // （register と同じ作法。approve/reject は同一 zone を共有）。
                .requestMatchers(
                    "/api/v1/parental-consent/approve",
                    "/api/v1/parental-consent/reject"
                ).permitAll()
                // F01.9 年齢区分設定管理（SYSTEM_ADMIN 限定）
                .requestMatchers("/api/v1/admin/age-group-settings/**").hasRole("SYSTEM_ADMIN")
                // 認可根治戦役 束A（Wave 0）: SYSTEM_ADMIN 専用の admin 系 API（docs/security/01 §4）。
                // 以下 6 系統を requestMatcher で SYSTEM_ADMIN 予約とする（deny-by-default は
                // 未認証しか弾かないため、ロール予約を別途明示する）。
                //
                // ※ per-scope（dashboard / permission-groups / feedbacks 等）はスコープ内 ADMIN が
                //   使うため、ここではパス単位のロール予約をせず authenticated() のままとする。
                //   これらの認可は「各 Controller の public 入口で
                //   accessControlService.checkAdminOrAbove(userId, scopeId, scopeType) を呼ぶ」方式で
                //   実施済み（Wave5 で回収完了。下記 §Wave5 参照）。entity 由来 scope の EP
                //   （feedbacks の respond/status）は entity から scope を読んでから認可し、
                //   引数差し替えによる越境は 404 で存在秘匿する。
                //   認可の在否は番人テスト AuthzControllerGuardArchTest（Wave4）が機械的に検査する。
                .requestMatchers("/api/v1/admin/stripe/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/reports/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/moderation/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/warning-re-reviews/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/users/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/onboarding/presets/**").hasRole("SYSTEM_ADMIN")
                // 認可根治戦役 Wave3 トランシェB4: F05.7 forms の SYSTEM_ADMIN 専用プリセット管理も
                // Wave0 と同じ requestMatcher 登録漏れ（authenticated() のみで到達可能）だったため格上げする。
                // Service 層の AccessControlService.checkSystemAdmin と二重防御になる。
                .requestMatchers("/api/v1/admin/form-presets/**").hasRole("SYSTEM_ADMIN")
                // 認可根治戦役 Wave5（admin 系 未回収エンドポイントの回収）:
                // 以下 3 系統も Wave0 と同じ方針で requestMatcher に登録する。いずれも
                // 「scope 引数を一切持たない」＝全テナント横断のデータを対象とするシステム級 API
                // のため SYSTEM_ADMIN 予約とする
                // （scope 引数を持つ per-scope API は上記 ※ のとおり Controller 入口で scope 認可する）。
                //   - seals            : 全ユーザーの電子印鑑の一覧・一括再生成
                //   - action-templates : 全体共通のモデレーション用アクションテンプレート CRUD
                //   - notifications    : 全ユーザー横断の通知統計
                // 各 Controller 入口の accessControlService.checkSystemAdmin と二重防御になる
                // （パス単位のロール予約はフィルタチェーン、checkSystemAdmin は user_roles を見る DB 判定で、
                //   互いに独立した機構のため一方の設定漏れをもう一方が捕捉する）。
                .requestMatchers("/api/v1/admin/seals/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/action-templates/**").hasRole("SYSTEM_ADMIN")
                .requestMatchers("/api/v1/admin/notifications/**").hasRole("SYSTEM_ADMIN")
                // F01.10 履歴書・職務経歴書（本人のみ完全非公開・全エンドポイント認証必須）
                .requestMatchers("/api/v1/resumes/**").authenticated()
                // F09.19.2 スポットライト配信（サービング/計測。content|view|visit すべて認証必須。§6.1/§11）
                .requestMatchers("/api/v1/spotlight/**").authenticated()
                // Phase E: GDPR パージ状況管理 API（SYSTEM_ADMIN 限定）
                .requestMatchers("/api/v1/system-admin/gdpr/**").hasRole("SYSTEM_ADMIN")
                // 外部 webhook（署名検証で認証＝JWT 非依存。docs/security/01 §3.6）
                // JWT を持たない外部システムが叩くため deny-by-default 反転後も permitAll が必須。
                // 各 Controller が署名/トークンを検証する（Stripe-Signature /
                // X-Line-Signature + パスシークレット / パストークン DB 照合）。
                // LINE は常に署名を検証し、正しくなければ 400（LINE_003）で拒否する。
                // ※ SES バウンス/苦情通知は F09.6 Phase 8a で SQS リスナー方式へ移行済み。
                //    HTTP 受け口（/api/v1/webhooks/ses）を廃止したため permitAll 行も撤去した
                //    （SQS は AWS 内部認証のため公開 HTTP エンドポイント不要・deny-by-default に戻す）。
                // 公開網漏れ是正: 署名検証コスト消費の連打を避けるため PublicApiRateLimitFilter の
                // WEBHOOK zone（120/min/IP）でレート制限あり（無制限にはしない）。
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/stripe").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/stripe/*").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/line/webhook/*").permitAll()
                // Incoming Webhook 受信口。ハンドラは IncomingWebhookController#processIncoming に
                // 実在する（@AuthorizedInService 付与・認可根治戦役 Wave5 監査済）。パス中のトークン
                // のみで認証するため、公開網漏れ是正で PublicApiRateLimitFilter の WEBHOOK zone
                // （120/min/IP）に登録しトークン総当りを抑止した。
                // ⚠️ 本行を「死んだルール」と誤認して撤去しかけた事故がある（2026-08-12）。撤去すると
                // deny-by-default に落ち、稼働中の Webhook 受信が全て 401 になる。ハンドラの実在は
                // IncomingWebhookController の @PostMapping("/api/v1/webhooks/incoming/{token}") で確認できる。
                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/incoming/*").permitAll()
                // F20.1 PR4 Billing Center: Stripe / Customer Portal / 3DS issuer からの
                // <b>top-level GET 復帰</b>（BC-16 / BC-28）。外部サイトからのブラウザ遷移であり
                // Authorization ヘッダを持たないため、deny-by-default のままでは
                // BillingReturnController へ到達する前に 401 になり、
                // 「未認証なら nonce を消費せず HttpOnly Cookie へ退避して /login へ 303」という
                // 設計そのものが起動しない（実測で確認済み）。
                // CSRF 防御は Origin/Referer ではなく署名済み state（HMAC + purpose + expiry）と
                // nonce の CAS 消費で行う（docs/features/F20.1_entitlement_billing/05_billing_center.md）。
                // ⚠️ ワイルドカード（"/billing/**"）では開けない。復帰用の 4 入口ちょうどだけを
                //    GET で開き、それ以外の /billing 配下は deny-by-default に残す。
                //    宣言と @GetMapping の実パス一致は BillingReturnPublicPathGuardTest が機械検証する。
                .requestMatchers(HttpMethod.GET, "/billing/checkout/success").permitAll()
                .requestMatchers(HttpMethod.GET, "/billing/checkout/cancel").permitAll()
                .requestMatchers(HttpMethod.GET, "/billing/portal/return").permitAll()
                .requestMatchers(HttpMethod.GET, "/billing/payment-action/return").permitAll()
                // WebSocket ハンドシェイク（SockJS）。STOMP CONNECT 時に
                // WebSocketAuthChannelInterceptor が JWT を検証するため、ハンドシェイク自体は
                // permitAll で許容する（docs/security/01 §5）。
                .requestMatchers("/ws/**").permitAll()
                // F19.1 Phase 2: Admin 向け投稿者識別モード切替 API（ADMIN / SYSTEM_ADMIN 限定）
                // は Controller 側の @PreAuthorize で制御。下記 system-admin 包括ルールと
                // .anyRequest().authenticated() で二重にガードされる。
                // system-admin 包括ルール（既存 gdpr ルールに加え二重ガード。docs/security/01 §4）。
                // SecurityConfig:173-178 の旧 TODO（email-outbox 等の permitAll フォールバック依存）を解消。
                .requestMatchers("/api/v1/system-admin/**").hasRole("SYSTEM_ADMIN")
                // deny-by-default: 上記許可リスト / ロール必須に該当しない全リクエストは認証必須。
                // 新規 Controller を追加した際に認可設定を忘れても無防備に公開されない
                // フェイルセーフ構造（docs/security/01 §1）。
                .anyRequest().authenticated()
            )
            // 未認証リクエストには 403 ではなく 401 を返す。
            // Spring Security のデフォルトでは匿名ユーザーが認証必須エンドポイントに
            // アクセスした場合 AccessDeniedException → 403 になる。
            // REST API ではアクセストークン期限切れ = 401 が正しいセマンティクスであり、
            // フロントエンドの refreshAccessToken() フローが 401 をトリガーとして
            // リフレッシュトークンによる再認証を行う設計のため明示的に 401 を設定する。
            //
            // accessDeniedHandler: 認証済みユーザーが権限不足のエンドポイントにアクセスした場合
            // 403 を返す。設定しないと Spring Security デフォルトの動作になり、
            // 一部ケースで 401 が返る（ExceptionTranslationFilter が 401 として処理する）ため
            // 明示的に COMMON_002（権限なし → 403 Forbidden）をレスポンスする。
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                // CMP-261113-1507: 本ハンドラは UserLocaleFilter より前で応答を書くため、利用者の言語
                // （users.locale → Accept-Language）は EarlyErrorResponseWriter で解決して訳す。
                // 縮小構成（Bean 不在）では ja 正本で同じ形を書く。
                .accessDeniedHandler((request, response, accessDeniedException) -> {
                    EarlyErrorResponseWriter writer = earlyErrorResponseWriterProvider.getIfAvailable();
                    if (writer != null) {
                        writer.write(request, response, HttpServletResponse.SC_FORBIDDEN, CommonErrorCode.COMMON_002);
                    } else {
                        EarlyErrorResponseWriter.writeJapanese(response, HttpServletResponse.SC_FORBIDDEN,
                                CommonErrorCode.COMMON_002);
                    }
                }))
            // API JSON 応答向けのセキュリティヘッダー（docs/security/03 §3）。
            // - frameOptions(deny): クリックジャッキング防止（X-Frame-Options: DENY）
            // - contentTypeOptions: MIME スニッフィング防止（X-Content-Type-Options: nosniff）
            // - referrerPolicy: クロスオリジンへの Referer 漏洩を最小化
            .headers(headers -> headers
                .frameOptions(frame -> frame.deny())
                .contentTypeOptions(org.springframework.security.config.Customizer.withDefaults())
                .referrerPolicy(referrer -> referrer.policy(
                    org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter
                        .ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN)))
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        // F10.1 メンテナンスモード: CORS の直後・JWT 認証より前に置く。期限切れトークンにも 401 でなく 503 を返し、
        // 更新の連発を防ぐ。503 にも CORS ヘッダーが付く。
        MaintenanceModeFilter maintenanceModeFilter = maintenanceModeFilterProvider.getIfAvailable();
        if (maintenanceModeFilter != null) {
            http.addFilterAfter(maintenanceModeFilter, CorsFilter.class);
        }

        // F14.1 代理入力 → F10.9 サポート閲覧の順に JWT 認証の直後へ置く。サポート閲覧フィルターは、
        // 検証のうえ認証を「本人の ID ＋ 本人のロール」に作り直す（運営者の権限は引き継がない）。
        // 本人の認証に作り直した後で保護者同意ゲート・各レートリミット・認可（AuthorizationFilter）が動くよう、
        // それらはすべて SupportAccessFilter の後ろに登録する（本人の状態ゲートはフィルター内でも毎回判定する）。
        http
            .addFilterAfter(proxyInputContextFilter, JwtAuthenticationFilter.class)
            .addFilterAfter(supportAccessFilter, ProxyInputContextFilter.class);

        // F01.9 保護者同意ゲート: 確定した SecurityContext の ppc クレームを見て
        // 保護者同意待ちユーザーの許可リスト外 API を 403 AUTH_070 で遮断する（401 は返さない）。
        // ObjectProvider で遅延解決し、Bean が存在するとき（本番・フル @SpringBootTest）のみ差す。
        // スライステスト（SecurityConfig 最小構成）では Bean 不在で getIfAvailable()==null → スキップ。
        ParentalConsentGateFilter gateFilter = parentalConsentGateFilterProvider.getIfAvailable();
        if (gateFilter != null) {
            http.addFilterAfter(gateFilter, SupportAccessFilter.class);
        }

        MarketMutationRateLimitFilter marketMutationRateLimitFilter =
                marketMutationRateLimitFilterProvider.getIfAvailable();
        if (marketMutationRateLimitFilter != null) {
            http.addFilterAfter(marketMutationRateLimitFilter, SupportAccessFilter.class);
        }

        // 活動統計の集計 API（F06.4 §15.2・毎分30件/ユーザー）。JWT 認証後に動かし、認可・集計の前に 429 で拒否する。
        // 他のレートリミットと同じく SupportAccessFilter の後ろに置き、サポート閲覧中は本人の ID で数える（F10.9）。
        ActivityStatsRateLimitFilter activityStatsRateLimitFilter = activityStatsRateLimitFilterProvider.getIfAvailable();
        if (activityStatsRateLimitFilter != null) {
            http.addFilterAfter(activityStatsRateLimitFilter, SupportAccessFilter.class);
        }

        http
            .addFilterBefore(publicApiRateLimitFilter, UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(adPublicEndpointRateLimitFilter, UsernamePasswordAuthenticationFilter.class)
            // F10.8 計測ビーコン（IP・60req/分）。未認証を許容する公開 POST のため JWT 認証より前段で制限する。
            .addFilterBefore(pageViewBeaconRateLimitFilter, UsernamePasswordAuthenticationFilter.class)
            // F03.10 代理指定レートリミット（§6・10req/分/ユーザー）。
            // 認証確定後（サポート閲覧フィルターの後）に動かし、確定した SecurityContext から userId を解決する。
            .addFilterAfter(scheduleDelegationRateLimitFilter, SupportAccessFilter.class)
            .addFilterAfter(eventDelegationRateLimitFilter, SupportAccessFilter.class)
            // F22.1 scope-tabs 並べ替え連打防止（§5・30req/分/ユーザー）。認証確定後に動かす。
            .addFilterAfter(dashboardScopeTabRateLimitFilter, SupportAccessFilter.class)
            // F17.2 ⑤相性表示（§8.4・30req/分/userId+villageId）。差分攻撃を村単位で捕捉。認証確定後に動かす。
            .addFilterAfter(villageAffinityRateLimitFilter, SupportAccessFilter.class)
            // 村招待の受諾（§5.5・10req/分/ユーザー）。トークン総当たりを回数で絞る。認証確定後に動かす。
            .addFilterAfter(villageInvitationAcceptRateLimitFilter, SupportAccessFilter.class);
        return http.build();
    }
}
