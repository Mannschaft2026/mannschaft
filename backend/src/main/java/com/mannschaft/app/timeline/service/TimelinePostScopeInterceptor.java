package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.SecurityUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;

/**
 * 投稿 ID をパス変数（{@code id} / {@code postId}）に持つタイムラインの全経路で、範囲外スコープ（村）の投稿を
 * 閉鎖中に塞ぐ入口（陣 A3-5）。判定は {@link TimelinePostScopeGate}。
 *
 * <p>対象は {@code /api/v1/timeline/posts/**}（詳細・返信一覧・更新・削除・固定・リアクション・投票）と
 * {@code /api/v1/timeline/bookmarks/**}。Controller ごとの個別判定は置かない。</p>
 */
@Component
@RequiredArgsConstructor
public class TimelinePostScopeInterceptor implements HandlerInterceptor {

    /** WebMvc スライス試験など、ゲートの Bean が無い文脈では何もしない。 */
    private final ObjectProvider<TimelinePostScopeGate> gateProvider;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        TimelinePostScopeGate gate = gateProvider.getIfAvailable();
        if (gate == null) {
            return true;
        }
        Object vars = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (vars instanceof Map<?, ?> map) {
            Long postId = parse(map.get("postId") != null ? map.get("postId") : map.get("id"));
            if (postId != null) {
                gate.requireOpenForViewer(postId, SecurityUtils.getCurrentUserIdOrNull());
            }
        }
        return true;
    }

    private static Long parse(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
