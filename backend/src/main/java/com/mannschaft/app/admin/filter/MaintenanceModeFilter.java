package com.mannschaft.app.admin.filter;

import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.i18n.EarlyErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * メンテナンス中のリクエストを 503 で遮断するフィルター（F10.1）。
 *
 * <p>CORS の直後・JWT 認証の前で動く（{@code SecurityConfig}）。通す・止めるはパスとメソッドだけで決め、
 * 利用者のロールは見ない。{@code /api/v1/system-admin/**} の認可は従来どおり後段が行う。</p>
 *
 * <p>依存は {@link ObjectProvider} で遅延解決する。{@code @WebMvcTest} 等の縮小構成では状態の Bean が無く、素通しする。</p>
 *
 * <p>TODO: 骨格のみ（CMP-261224-2207 第1陣で実装する）。現状は常に素通しする。</p>
 */
@Component
@RequiredArgsConstructor
public class MaintenanceModeFilter extends OncePerRequestFilter {

    private final ObjectProvider<MaintenanceModeStateHolder> stateHolderProvider;
    private final ObjectProvider<EarlyErrorResponseWriter> errorResponseWriterProvider;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        filterChain.doFilter(request, response);
    }
}
