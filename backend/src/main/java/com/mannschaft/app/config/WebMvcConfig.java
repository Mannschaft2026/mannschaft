package com.mannschaft.app.config;

import com.mannschaft.app.config.webmvc.UserZoneLocalDateTimeFormatter;
import com.mannschaft.app.supportaccess.web.SupportAccessHandlerInterceptor;
import java.time.LocalDateTime;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.format.FormatterRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring MVC カスタム設定。
 *
 * <p>スコープのスラッグ（slug）→ 内部 BIGINT ID 変換を登録する。</p>
 *
 * <ul>
 *   <li>{@link ScopeSlugIdConverter}（{@code String→Long}）: slug 解決を許すのは、マッチしたパターン上で
 *       直前リテラルが {@code teams} / {@code organizations} の {@code @PathVariable} だけ（teams→チーム、
 *       organizations→組織）。クエリ・ヘッダ・注釈なし・DTO フィールド・scope でないパス変数・種類が変数のパス
 *       （{@code /scopes/{scopeType}/{scopeId}} 等）は<b>数値 ID のみ</b>で、非数値は 400。
 *       値一致や引数名での推測はしない（越境の根治。CMP-261125-2124・CMP-261126-1100、2026-12-02 マスター決定）。</li>
 *   <li>{@link OrgScopeIdConverter}（{@code String→}{@link OrgScopeId}） / {@link TeamScopeIdConverter}
 *       （{@code String→}{@link TeamScopeId}）: ネスト二重スコープ
 *       {@code /organizations/{orgId}/teams/{teamId}} を持つコントローラ用（課題 #12・案A）。
 *       org/team を <b>型で</b>分離し、同一 slug でも変換器が一意に選ばれるため誤解決しない。
 *       変換先の型が異なるので {@link ScopeSlugIdConverter} とは競合しない。</li>
 * </ul>
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final ScopeSlugIdConverter scopeSlugIdConverter;
    private final OrgScopeIdConverter orgScopeIdConverter;
    private final TeamScopeIdConverter teamScopeIdConverter;

    public WebMvcConfig(@Lazy ScopeSlugIdConverter scopeSlugIdConverter,
                        @Lazy OrgScopeIdConverter orgScopeIdConverter,
                        @Lazy TeamScopeIdConverter teamScopeIdConverter) {
        this.scopeSlugIdConverter = scopeSlugIdConverter;
        this.orgScopeIdConverter = orgScopeIdConverter;
        this.teamScopeIdConverter = teamScopeIdConverter;
    }

    /**
     * F10.9 サポート閲覧の第2層: {@code @SupportAccessDenied} の付いた handler を代理中に拒否する。
     * 依存を持たない（状態は SupportAccessContextHolder）ため、スライステストでも追加の Bean を要しない。
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new SupportAccessHandlerInterceptor());
    }

    @Override
    public void addFormatters(FormatterRegistry registry) {
        registry.addConverter(scopeSlugIdConverter);
        registry.addConverter(orgScopeIdConverter);
        registry.addConverter(teamScopeIdConverter);

        // クエリパラメータ／パス変数の LocalDateTime を、リクエストボディ（Jackson）と同じ規則で
        // サーバー保持形式（Asia/Tokyo の壁時計）へ解釈する（Issue #2508 Phase 1）。
        // fieldType 指定の 1 本で @DateTimeFormat(iso=…) / pattern=… / アノテーション無し の
        // すべてを掌握できるため、コントローラ側のアノテーションは変更していない。
        registry.addFormatterForFieldType(LocalDateTime.class, new UserZoneLocalDateTimeFormatter());
    }
}
