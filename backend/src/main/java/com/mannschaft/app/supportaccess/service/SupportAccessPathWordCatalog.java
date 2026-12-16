package com.mannschaft.app.supportaccess.service;

import com.mannschaft.app.supportaccess.filter.SupportAccessPathPolicy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.HashSet;
import java.util.Set;

/**
 * 退会時の閲覧記録の匿名化で、request_path に残してよい「固定の語」の許可リスト（{@link SupportAccessPathRedactor}）。
 *
 * <p>根拠: 固定の語は、アプリの実際のルート表（Spring MVC の {@code RequestMappingHandlerMapping} に登録された各パターンの
 * リテラルセグメント。{@code teams}・{@code schedules} など「どの種類の画面か」を表す語）と、
 * {@link SupportAccessPathPolicy#fixedWords()}（拒否ルールが名前を挙げる語）、{@code api}・{@code v1} だけ。
 * ルート表に無い語は、利用者が付けた名前（slug・ハンドル等）かもしれないので残さない。
 * ルート表は起動後に固定なので、初回の利用時に作って保持する（ルート表が空のうちは保持しない）。</p>
 */
@Component
public class SupportAccessPathWordCatalog {

    private final ObjectProvider<RequestMappingHandlerMapping> handlerMappings;
    private volatile Set<String> words;

    public SupportAccessPathWordCatalog(ObjectProvider<RequestMappingHandlerMapping> handlerMappings) {
        this.handlerMappings = handlerMappings;
    }

    /** 固定の語の許可リスト（小文字・ハイフン・バージョンの形のものだけ）。 */
    public Set<String> words() {
        Set<String> cached = words;
        if (cached != null) {
            return cached;
        }
        Set<String> built = new HashSet<>(SupportAccessPathPolicy.fixedWords());
        built.add("api");
        built.add("v1");
        boolean fromRoutes = false;
        for (RequestMappingHandlerMapping mapping : handlerMappings.orderedStream().toList()) {
            for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
                for (String pattern : info.getPatternValues()) {
                    for (String segment : pattern.split("/")) {
                        if (!segment.isEmpty() && SupportAccessPathRedactor.isWordShape(segment)) {
                            built.add(segment);
                            fromRoutes = true;
                        }
                    }
                }
            }
        }
        Set<String> result = Set.copyOf(built);
        if (fromRoutes) {
            words = result;
        }
        return result;
    }
}
