package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.featuregate.ExtendedScopeView.Mode;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.HeaderKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 表示版の照合部品 {@link ExtendedScopeView} の単体試験（陣 A4-7 T0・S0）。
 *
 * <p>実 API での 400・403・409 は扱わない（業務 Service が照合を呼ぶのは T2・T3a・T4 で、そちらの試験が扱う）。
 * ここでは部品の契約（一致・不一致・欠落・不正値・HTTP 要求がないとき）と、エラーコード 002・003 の HTTP ステータスを固定する。</p>
 */
@DisplayName("ExtendedScopeView: 表示版の照合部品（A4-7 T0 / S0）")
class ExtendedScopeViewTest {

    private final ExtendedScopeGate gate = mock(ExtendedScopeGate.class);
    private final ExtendedScopeView view = new ExtendedScopeView(gate);

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    private MockHttpServletRequest bindRequest(String... headerValues) {
        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/api/v1/x");
        for (String v : headerValues) {
            request.addHeader(ExtendedScopeView.HEADER_NAME, v);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return request;
    }

    private static void assertGate(Throwable t, ErrorCode expected) {
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getErrorCode()).isSameAs(expected);
    }

    @Nested
    @DisplayName("current()")
    class Current {

        @Test
        @DisplayName("ヘッダ名と値は OPEN / CLOSED の 2 値")
        void 定数() {
            assertThat(ExtendedScopeView.HEADER_NAME).isEqualTo("X-Extended-Scope-View");
            assertThat(Mode.values()).extracting(Enum::name).containsExactly("OPEN", "CLOSED");
        }

        @ParameterizedTest(name = "isOpen={0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("HTTP 要求の中では閉鎖キーを 1 回だけ評価して要求属性に保存する")
        void 要求内で一回だけ評価する(boolean open) {
            bindRequest();
            when(gate.isOpen()).thenReturn(open);

            Mode first = view.current();
            Mode second = view.current();
            Mode third = view.current();

            assertThat(first).isEqualTo(open ? Mode.OPEN : Mode.CLOSED);
            assertThat(second).isEqualTo(first);
            assertThat(third).isEqualTo(first);
            verify(gate, times(1)).isOpen();
        }

        @Test
        @DisplayName("別の要求では評価し直す（要求属性は要求ごと）")
        void 要求ごとに評価する() {
            bindRequest();
            when(gate.isOpen()).thenReturn(true);
            assertThat(view.current()).isEqualTo(Mode.OPEN);

            bindRequest();
            when(gate.isOpen()).thenReturn(false);
            assertThat(view.current()).isEqualTo(Mode.CLOSED);
        }

        @Test
        @DisplayName("HTTP 要求がないとき（Service 直接呼び・バッチ）は ExtendedScopeGate.isOpen() をそのまま評価する")
        void 要求がなければゲートに委ねる() {
            when(gate.isOpen()).thenReturn(true);
            assertThat(view.current()).isEqualTo(Mode.OPEN);
            when(gate.isOpen()).thenReturn(false);
            assertThat(view.current()).isEqualTo(Mode.CLOSED);
            assertThat(view.isClosed()).isTrue();
        }
    }

    @Nested
    @DisplayName("requireMatch(kind)")
    class RequireMatch {

        @Test
        @DisplayName("OPTIONAL: ヘッダが無ければ素通し（照合しない。閉鎖の判定もここでは行わない）")
        void 任意でヘッダなしは素通し() {
            bindRequest();
            when(gate.isOpen()).thenReturn(false);
            assertThatCode(() -> view.requireMatch(HeaderKind.OPTIONAL)).doesNotThrowAnyException();
        }

        @ParameterizedTest(name = "{0} は現在の表示版と一致")
        @ValueSource(strings = {"OPEN", "CLOSED"})
        @DisplayName("OPTIONAL / REQUIRED: 現在の表示版と一致すれば通る")
        void 一致すれば通る(String sent) {
            bindRequest(sent);
            when(gate.isOpen()).thenReturn("OPEN".equals(sent));
            assertThatCode(() -> view.requireMatch(HeaderKind.OPTIONAL)).doesNotThrowAnyException();
            assertThatCode(() -> view.requireMatch(HeaderKind.REQUIRED)).doesNotThrowAnyException();
        }

        @ParameterizedTest(name = "送った表示版 {0}")
        @ValueSource(strings = {"OPEN", "CLOSED"})
        @DisplayName("OPTIONAL / REQUIRED: 現在と違えば 409 FEATURE_GATE_002")
        void 不一致は002(String sent) {
            bindRequest(sent);
            when(gate.isOpen()).thenReturn(!"OPEN".equals(sent));
            assertGate(org.assertj.core.api.Assertions.catchThrowable(
                    () -> view.requireMatch(HeaderKind.OPTIONAL)), FeatureGateErrorCode.FEATURE_GATE_002);
            assertGate(org.assertj.core.api.Assertions.catchThrowable(
                    () -> view.requireMatch(HeaderKind.REQUIRED)), FeatureGateErrorCode.FEATURE_GATE_002);
        }

        @Test
        @DisplayName("REQUIRED: ヘッダが無ければ 400 FEATURE_GATE_003（閉鎖の状態に関係なく）")
        void 必須でヘッダなしは003() {
            for (boolean open : new boolean[]{true, false}) {
                bindRequest();
                when(gate.isOpen()).thenReturn(open);
                assertGate(org.assertj.core.api.Assertions.catchThrowable(
                        () -> view.requireMatch(HeaderKind.REQUIRED)), FeatureGateErrorCode.FEATURE_GATE_003);
            }
        }

        @ParameterizedTest(name = "値 [{0}]")
        @ValueSource(strings = {"", " ", "open", "Closed", "OPEN ", "1", "true", "OPEN,CLOSED", "unknown"})
        @DisplayName("OPTIONAL / REQUIRED: 値が OPEN／CLOSED 以外なら 400 FEATURE_GATE_003（形式の検査は照合より先）")
        void 不正値は003(String value) {
            bindRequest(value);
            when(gate.isOpen()).thenReturn(true);
            assertGate(org.assertj.core.api.Assertions.catchThrowable(
                    () -> view.requireMatch(HeaderKind.OPTIONAL)), FeatureGateErrorCode.FEATURE_GATE_003);
            assertGate(org.assertj.core.api.Assertions.catchThrowable(
                    () -> view.requireMatch(HeaderKind.REQUIRED)), FeatureGateErrorCode.FEATURE_GATE_003);
        }

        @Test
        @DisplayName("ヘッダが複数行あれば（同じ値でも）400 FEATURE_GATE_003")
        void 複数ヘッダは003() {
            bindRequest("OPEN", "OPEN");
            when(gate.isOpen()).thenReturn(true);
            assertGate(org.assertj.core.api.Assertions.catchThrowable(
                    () -> view.requireMatch(HeaderKind.OPTIONAL)), FeatureGateErrorCode.FEATURE_GATE_003);
        }

        @Test
        @DisplayName("RESPONSE_ONLY は照合の対象ではないので引数として受け付けない")
        void レスポンスのみは受け付けない() {
            bindRequest();
            assertThatThrownBy(() -> view.requireMatch(HeaderKind.RESPONSE_ONLY))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("HTTP 要求がないとき: OPTIONAL・REQUIRED とも照合せず素通し（ヘッダの検証の境界だけを省く）")
        void 要求がなければ素通し() {
            when(gate.isOpen()).thenReturn(false);
            assertThatCode(() -> view.requireMatch(HeaderKind.OPTIONAL)).doesNotThrowAnyException();
            assertThatCode(() -> view.requireMatch(HeaderKind.REQUIRED)).doesNotThrowAnyException();
            // 閉鎖の判定そのものは呼び出し側が ExtendedScopeGate / current() で行うので、ここでは評価も要らない
            verify(gate, never()).isOpen();
        }
    }

    @Nested
    @DisplayName("requireMatch()（対象一覧の区分を要求属性から引く）")
    class RequireMatchByTarget {

        @Test
        @DisplayName("interceptor が付けた区分 REQUIRED ならヘッダなしで 400、OPTIONAL なら素通し")
        void 区分に従う() {
            MockHttpServletRequest required = bindRequest();
            required.setAttribute(ExtendedScopeView.KIND_ATTRIBUTE, HeaderKind.REQUIRED);
            assertGate(org.assertj.core.api.Assertions.catchThrowable(view::requireMatch),
                    FeatureGateErrorCode.FEATURE_GATE_003);

            MockHttpServletRequest optional = bindRequest();
            optional.setAttribute(ExtendedScopeView.KIND_ATTRIBUTE, HeaderKind.OPTIONAL);
            assertThatCode(view::requireMatch).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("区分が付いていない要求（対象外の API から呼ばれた場合）は OPTIONAL 扱い（値があれば照合する）")
        void 区分なしは任意扱い() {
            bindRequest();
            assertThatCode(view::requireMatch).doesNotThrowAnyException();

            bindRequest("CLOSED");
            when(gate.isOpen()).thenReturn(true);
            assertGate(org.assertj.core.api.Assertions.catchThrowable(view::requireMatch),
                    FeatureGateErrorCode.FEATURE_GATE_002);
        }

        @Test
        @DisplayName("HTTP 要求がなければ素通し")
        void 要求なしは素通し() {
            assertThatCode(view::requireMatch).doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("エラーコード FEATURE_GATE_002・003")
    class ErrorCodes {

        private final GlobalExceptionHandler handler = new GlobalExceptionHandler(new StaticMessageSource());

        @Test
        @DisplayName("コード文字列・文言・Severity")
        void 宣言() {
            assertThat(FeatureGateErrorCode.FEATURE_GATE_002.getCode()).isEqualTo("FEATURE_GATE_002");
            assertThat(FeatureGateErrorCode.FEATURE_GATE_002.getMessage())
                    .isEqualTo("提供中の機能が変わりました。画面を読み直してください");
            assertThat(FeatureGateErrorCode.FEATURE_GATE_003.getCode()).isEqualTo("FEATURE_GATE_003");
            assertThat(FeatureGateErrorCode.FEATURE_GATE_003.getMessage())
                    .isEqualTo("画面が古い可能性があります。読み直してください");
            assertThat(FeatureGateErrorCode.FEATURE_GATE_002.getSeverity()).isEqualTo(ErrorCode.Severity.WARN);
            assertThat(FeatureGateErrorCode.FEATURE_GATE_003.getSeverity()).isEqualTo(ErrorCode.Severity.WARN);
        }

        @Test
        @DisplayName("GlobalExceptionHandler の応答: 002 は 409、003 は 400、001 は従来どおり 403")
        void ステータスの登録() {
            assertThat(statusOf(FeatureGateErrorCode.FEATURE_GATE_002)).isEqualTo(HttpStatus.CONFLICT);
            assertThat(statusOf(FeatureGateErrorCode.FEATURE_GATE_003)).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(statusOf(FeatureGateErrorCode.FEATURE_GATE_001)).isEqualTo(HttpStatus.FORBIDDEN);
        }

        @Test
        @DisplayName("ERROR_CODE_STATUS_MAP に 002 -> CONFLICT・003 -> BAD_REQUEST が明示登録されている（番人 ErrorCodeHttpStatusDeclarationGuardTest 向け）")
        void 明示登録() throws Exception {
            String source = java.nio.file.Files.readString(java.nio.file.Paths.get(
                    "src", "main", "java", "com", "mannschaft", "app", "common", "GlobalExceptionHandler.java"))
                    .replaceAll("\\s+", "");
            assertThat(source).contains("Map.entry(\"FEATURE_GATE_002\",HttpStatus.CONFLICT)");
            assertThat(source).contains("Map.entry(\"FEATURE_GATE_003\",HttpStatus.BAD_REQUEST)");
        }

        private HttpStatus statusOf(ErrorCode code) {
            ResponseEntity<ErrorResponse> response = handler.handleBusinessException(new BusinessException(code));
            return HttpStatus.valueOf(response.getStatusCode().value());
        }
    }
}
