package com.mannschaft.app.config.webmvc;

import com.mannschaft.app.config.webmvc.ErrorResponseContentNegotiationConfig.JsonFallbackExceptionHandlerExceptionResolver;
import com.mannschaft.app.config.webmvc.ErrorResponseContentNegotiationConfig.JsonFallbackStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.accept.HeaderContentNegotiationStrategy;
import org.springframework.web.context.request.ServletWebRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * エラー応答の内容交渉（陣 A1・D2）の単体試験。実 HTTP での 403（Accept によらず）は
 * {@code ExtendedScopeClosureIT}（AC13）が固める。
 */
@DisplayName("エラー応答の内容交渉: JSON を受け付けない Accept にだけ application/json を補う（陣A1 D2）")
class ErrorResponseContentNegotiationConfigTest {

    private final JsonFallbackStrategy strategy = new JsonFallbackStrategy(new HeaderContentNegotiationStrategy());

    @Test
    @DisplayName("Accept が JSON と両立しない（image/gif・text/html・application/pdf・text/csv）なら末尾に application/json を補う")
    void appendsJsonWhenAcceptIsIncompatible() throws Exception {
        for (String accept : List.of("image/gif", "text/html", "application/pdf", "text/csv")) {
            assertThat(resolve(accept))
                    .as(accept)
                    .containsExactly(MediaType.parseMediaType(accept), MediaType.APPLICATION_JSON);
        }
    }

    @Test
    @DisplayName("Accept が JSON と両立する（application/json・*/*・未指定・混在）なら手を加えない")
    void keepsAcceptWhenJsonIsAcceptable() throws Exception {
        assertThat(resolve("application/json")).containsExactly(MediaType.APPLICATION_JSON);
        assertThat(resolve("*/*")).containsExactly(MediaType.ALL);
        assertThat(resolve(null)).containsExactly(MediaType.ALL);
        assertThat(resolve("image/gif, application/json"))
                .containsExactly(MediaType.IMAGE_GIF, MediaType.APPLICATION_JSON);
        assertThat(resolve("application/*")).containsExactly(MediaType.parseMediaType("application/*"));
    }

    @Test
    @DisplayName("不正な Accept ヘッダーの扱いは元の内容交渉に任せる（握りつぶさない）")
    void malformedAcceptIsDelegated() {
        assertThatThrownBy(() -> resolve("not a media type"))
                .isInstanceOf(HttpMediaTypeNotAcceptableException.class);
    }

    @Test
    @DisplayName("例外リゾルバーは受け取った内容交渉マネージャーを包んで使う")
    void resolverWrapsTheGivenManager() throws Exception {
        JsonFallbackExceptionHandlerExceptionResolver resolver = new JsonFallbackExceptionHandlerExceptionResolver();
        resolver.setContentNegotiationManager(new org.springframework.web.accept.ContentNegotiationManager());

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(HttpHeaders.ACCEPT, MediaType.IMAGE_GIF_VALUE);
        assertThat(resolver.getContentNegotiationManager().resolveMediaTypes(new ServletWebRequest(request)))
                .containsExactly(MediaType.IMAGE_GIF, MediaType.APPLICATION_JSON);
    }

    private List<MediaType> resolve(String accept) throws HttpMediaTypeNotAcceptableException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (accept != null) {
            request.addHeader(HttpHeaders.ACCEPT, accept);
        }
        return strategy.resolveMediaTypes(new ServletWebRequest(request));
    }
}
