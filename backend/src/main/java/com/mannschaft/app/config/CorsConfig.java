package com.mannschaft.app.config;

import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * CORS 設定。
 *
 * <p>Spring Security の .cors() DSL 経由で SecurityFilterChain の先頭に組み込まれる。
 * これにより 401/403 などのエラーレスポンスにも必ず CORS ヘッダーが付与される。</p>
 *
 * <p>開発環境では localhost:3000（Nuxt）と localhost:8080 を許可。
 * 本番環境では環境変数 {@code MANNSCHAFT_ALLOWED_ORIGINS} からカンマ区切りで取得する。</p>
 */
@Configuration
public class CorsConfig {

    /** 許可するオリジン。未設定時は開発用デフォルト値を使用。 */
    @Value("${mannschaft.allowed-origins:http://localhost:3000,http://localhost:8080}")
    private String allowedOrigins;

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();

        // オリジン設定
        List<String> origins = Arrays.asList(allowedOrigins.split(","));
        config.setAllowedOrigins(origins);

        // 許可メソッド
        config.setAllowedMethods(List.of(
                "GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));

        // 全ヘッダーを許可（表示版ヘッダ X-Extended-Scope-View は陣 A4-7 の契約なので、"*" に頼らず明示も残す）
        config.setAllowedHeaders(List.of("*", ExtendedScopeView.HEADER_NAME));

        // FE が読める応答ヘッダ。範囲外機能の表示版（OPEN／CLOSED の 2 値だけで機微な情報は含まない）を公開する
        config.setExposedHeaders(List.of(ExtendedScopeView.HEADER_NAME));

        // Cookie・Authorization ヘッダーの送信を許可
        config.setAllowCredentials(true);

        // プリフライトキャッシュ: 1時間
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);

        return source;
    }
}
