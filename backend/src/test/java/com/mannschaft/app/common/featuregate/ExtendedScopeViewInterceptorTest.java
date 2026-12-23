package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.HeaderKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ExtendedScopeViewInterceptor} の単体試験（陣 A4-7 T0・S0）。
 * 一覧に当たる要求だけ表示版を評価し、応答ヘッダと {@code Cache-Control: no-store}（GET）を付ける。
 */
@DisplayName("ExtendedScopeViewInterceptor（A4-7 T0 / S0）")
class ExtendedScopeViewInterceptorTest {

    private final ExtendedScopeGate gate = mock(ExtendedScopeGate.class);
    private final ExtendedScopeView view = new ExtendedScopeView(gate);
    private final ExtendedScopeViewInterceptor interceptor = new ExtendedScopeViewInterceptor(view);

    @SuppressWarnings("unused")
    public void sampleHandler() {
    }

    private HandlerMethod handler() throws NoSuchMethodException {
        return new HandlerMethod(this, ExtendedScopeViewInterceptorTest.class.getMethod("sampleHandler"));
    }

    private MockHttpServletRequest request(String method, String bestMatchingPattern) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/dummy");
        if (bestMatchingPattern != null) {
            request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, bestMatchingPattern);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return request;
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("対象の GET: 応答ヘッダ（OPEN／CLOSED）と no-store を付け、閉鎖キーは 1 回だけ評価する")
    void 対象のGET() throws Exception {
        for (boolean open : new boolean[]{true, false}) {
            when(gate.isOpen()).thenReturn(open);
            MockHttpServletRequest request = request("GET", "/api/v1/teams/{teamSlug}/permission-groups");
            MockHttpServletResponse response = new MockHttpServletResponse();

            assertThat(interceptor.preHandle(request, response, handler())).isTrue();

            assertThat(response.getHeader("X-Extended-Scope-View")).isEqualTo(open ? "OPEN" : "CLOSED");
            assertThat(response.getHeader("Cache-Control")).contains("no-store");
            assertThat(request.getAttribute(ExtendedScopeView.KIND_ATTRIBUTE)).isEqualTo(HeaderKind.RESPONSE_ONLY);
            // Service 側の current() は要求属性を使い、二度目の評価をしない
            view.current();
            view.current();
        }
        verify(gate, times(2)).isOpen();
    }

    @Test
    @DisplayName("対象の書き込み: 応答ヘッダを付け、区分を要求属性に残す。Cache-Control は触らない")
    void 対象の書き込み() throws Exception {
        when(gate.isOpen()).thenReturn(false);
        MockHttpServletRequest request = request("PUT", "/api/v1/admin/member-permissions");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, handler())).isTrue();

        assertThat(response.getHeader("X-Extended-Scope-View")).isEqualTo("CLOSED");
        assertThat(response.getHeader("Cache-Control")).isNull();
        assertThat(request.getAttribute(ExtendedScopeView.KIND_ATTRIBUTE)).isEqualTo(HeaderKind.OPTIONAL);
    }

    @Test
    @DisplayName("対象外の API: ヘッダを付けず、閉鎖キーも評価しない（キャッシュ参照を増やさない）")
    void 対象外() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/v1/notification-settings");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, handler())).isTrue();

        assertThat(response.getHeader("X-Extended-Scope-View")).isNull();
        assertThat(response.getHeader("Cache-Control")).isNull();
        verify(gate, never()).isOpen();
    }

    @Test
    @DisplayName("メソッドが違えば対象外（GET だけの対象に PUT を付けない）")
    void メソッド違いは対象外() throws Exception {
        MockHttpServletRequest request = request("PUT", "/api/v1/permissions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, handler())).isTrue();
        assertThat(response.getHeader("X-Extended-Scope-View")).isNull();
        verify(gate, never()).isOpen();
    }

    @Test
    @DisplayName("ハンドラのメソッドでないもの（プリフライト・静的資源）と、一致パターンの無い要求は対象外")
    void ハンドラ以外は対象外() throws Exception {
        MockHttpServletRequest request = request("OPTIONS", "/api/v1/permissions");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isTrue();
        assertThat(response.getHeader("X-Extended-Scope-View")).isNull();

        MockHttpServletRequest noPattern = request("GET", null);
        MockHttpServletResponse response2 = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(noPattern, response2, handler())).isTrue();
        assertThat(response2.getHeader("X-Extended-Scope-View")).isNull();
        verify(gate, never()).isOpen();
    }
}
