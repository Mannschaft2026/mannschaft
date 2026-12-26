package com.mannschaft.app.supportaccess.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@DisplayName("閲覧記録の匿名化の固定語カタログ（ルート表＋PathPolicy 由来）")
class SupportAccessPathWordCatalogTest {

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("ルート表のリテラルセグメント（小文字・ハイフン）と PathPolicy の固定語・api・v1 を含み、パス変数と数字混じりは含まない")
    void buildsFromRouteTableAndPolicy() throws Exception {
        RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
        Method any = getClass().getDeclaredMethod("buildsFromRouteTableAndPolicy");
        given(mapping.getHandlerMethods()).willReturn(Map.of(
                RequestMappingInfo.paths("/api/v1/teams/{teamId}/member-cards/x1").build(),
                new org.springframework.web.method.HandlerMethod(this, any)));
        ObjectProvider<RequestMappingHandlerMapping> provider = mock(ObjectProvider.class);
        given(provider.orderedStream()).willReturn(Stream.of(mapping));

        Set<String> words = new SupportAccessPathWordCatalog(provider).words();

        assertThat(words).contains("api", "v1", "teams", "member-cards", "billing", "support-access", "system-admin");
        assertThat(words).doesNotContain("{teamId}", "x1", "");
    }
}
