package com.mannschaft.app.config.webmvc;

import org.springframework.boot.autoconfigure.web.servlet.WebMvcRegistrations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.accept.ContentNegotiationManager;
import org.springframework.web.accept.ContentNegotiationStrategy;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;

import java.util.ArrayList;
import java.util.List;

/**
 * エラー応答（{@code @ExceptionHandler} の戻り値）の内容交渉を、Accept ヘッダーが JSON を受け付けない場合でも
 * JSON 本文で書けるようにする（先行リリース戦役 陣 A1・D2。既存不具合の根治）。
 *
 * <h2>何が起きていたか</h2>
 * <p>画像・HTML・PDF・CSV を返すエンドポイント（{@code produces} が JSON 以外）に、その形式の Accept
 * （例 {@code Accept: image/gif}）でリクエストが来て業務例外（{@code BusinessException} 等）が投げられると、
 * {@code GlobalExceptionHandler} は {@code ResponseEntity<ErrorResponse>}（JSON 本文）を返す。
 * ところが例外処理の戻り値も通常の内容交渉にかかり、Accept（{@code image/gif}）と書き出せる形式
 * （{@code application/json}）が一致しないため {@code HttpMediaTypeNotAcceptableException} になる。
 * {@code ExceptionHandlerExceptionResolver} はこの失敗を「例外ハンドラーの失敗」として捨てて元の例外を投げ直すので、
 * 応答は {@code ServletException}（500 相当）になり、本来の 403・404 等が失われていた。
 * （{@code produces} の制約そのものは {@code DispatcherServlet#processHandlerException} が例外処理の前に外すので、
 * 問題は Accept との不一致だけである。）</p>
 *
 * <h2>どう直すか</h2>
 * <p>例外処理専用の内容交渉で、クライアントの Accept に JSON と両立する型が無いときに限り、
 * 末尾へ {@code application/json} を補う。Accept に JSON と両立する型（{@code application/json}・{@code *}{@code /*} 等）が
 * あれば手を加えない。成功応答の内容交渉（{@code RequestMappingHandlerAdapter}）には一切触れない。
 * API のエラー契約は JSON 本文（{@code ErrorResponse}）であり、エラー時に限ってはクライアントが求めた
 * 画像・HTML 等の形式で書けないのだから、状態コードと JSON 本文を返すのが正しい。
 * 例外を握りつぶしたり状態コードを差し替えたりはしない。</p>
 *
 * <p>Spring Boot は {@link WebMvcRegistrations} が返す {@link ExceptionHandlerExceptionResolver} を採用した後、
 * {@code WebMvcConfigurationSupport#addDefaultHandlerExceptionResolvers} で
 * {@code setContentNegotiationManager}（共通の {@code mvcContentNegotiationManager}）を呼び、
 * その後で {@code afterPropertiesSet} により戻り値ハンドラーを組み立てる。よって setter で受け取った
 * マネージャーを包めば、例外処理の戻り値ハンドラーだけが包んだマネージャーを使う。</p>
 */
@Configuration
public class ErrorResponseContentNegotiationConfig {

    @Bean
    public WebMvcRegistrations errorResponseContentNegotiationRegistrations() {
        return new WebMvcRegistrations() {
            @Override
            public ExceptionHandlerExceptionResolver getExceptionHandlerExceptionResolver() {
                return new JsonFallbackExceptionHandlerExceptionResolver();
            }
        };
    }

    /** 受け取った内容交渉マネージャーを {@link JsonFallbackStrategy} で包む例外リゾルバー。 */
    static class JsonFallbackExceptionHandlerExceptionResolver extends ExceptionHandlerExceptionResolver {

        @Override
        public void setContentNegotiationManager(ContentNegotiationManager contentNegotiationManager) {
            super.setContentNegotiationManager(new ContentNegotiationManager(new JsonFallbackStrategy(contentNegotiationManager)));
        }
    }

    /**
     * Accept に JSON と両立する型が無ければ、末尾に {@code application/json} を補う内容交渉。
     * Accept の解釈そのもの（不正な Accept ヘッダーでの例外を含む）は元のマネージャーに任せる。
     */
    static class JsonFallbackStrategy implements ContentNegotiationStrategy {

        private final ContentNegotiationStrategy delegate;

        JsonFallbackStrategy(ContentNegotiationStrategy delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<MediaType> resolveMediaTypes(NativeWebRequest request) throws HttpMediaTypeNotAcceptableException {
            List<MediaType> requested = delegate.resolveMediaTypes(request);
            for (MediaType type : requested) {
                if (type.isCompatibleWith(MediaType.APPLICATION_JSON)) {
                    return requested;
                }
            }
            List<MediaType> withJson = new ArrayList<>(requested);
            withJson.add(MediaType.APPLICATION_JSON);
            return withJson;
        }
    }
}
