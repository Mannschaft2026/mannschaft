package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.common.KeyValue;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 試練（CMP-261227-0802）: 分散トレースの {@code http.url} に生の URI を入れず、ルートのひな形だけを入れる。
 *
 * <p>実際に出力される span の検証は {@link TraceUrlSecretLeakIT}。本クラスは値の決め方だけを速く固定する。</p>
 */
@DisplayName("試練 CMP-261227-0802: http.url はルートのひな形、path.ids は数字の ID だけ")
class RouteTemplateServerRequestObservationConventionTest {

    private static final String SECRET = "cmp0802PlaintextProbeAbCdEf0123456789";

    private final RouteTemplateServerRequestObservationConvention convention =
            new RouteTemplateServerRequestObservationConvention();

    @Test
    @DisplayName("ひな形があるとき: http.url はひな形")
    void ひな形があればhttpUrlはひな形() {
        ServerRequestObservationContext context = context("/api/v1/line/webhook/" + SECRET);
        context.setPathPattern("/api/v1/line/webhook/{webhookSecret}");

        assertThat(highCardinality(context)).containsExactly(
                Map.entry("http.url", "/api/v1/line/webhook/{webhookSecret}"));
    }

    @Test
    @DisplayName("ひな形が無いとき: http.url は全セグメントが {segment}")
    void ひな形が無ければ全セグメントを置き換える() {
        ServerRequestObservationContext context = context("/api/v1/line/webhook/" + SECRET);

        assertThat(highCardinality(context)).containsExactly(
                Map.entry("http.url", "/{segment}/{segment}/{segment}/{segment}/{segment}"));
    }

    @Test
    @DisplayName("carrier が null のとき: 既定の convention と同じ値で、例外にならない")
    void carrierがnullなら既定と同じ() {
        ServerRequestObservationContext context = context("/unused");
        context.setCarrier(null);

        assertThat(convention.getHighCardinalityKeyValues(context))
                .containsExactlyElementsOf(
                        new DefaultServerRequestObservationConvention().getHighCardinalityKeyValues(context));
    }

    @Test
    @DisplayName("path.ids: 変数名が id／*Id で値が数字だけのものだけを入れる")
    void pathIdsは数字のIDだけ() {
        ServerRequestObservationContext context = context("/x");
        context.setPathPattern("/api/v1/teams/{teamId}/items/{id}/{token}/{slugId}");
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("teamId", "42");
        variables.put("id", "7");
        variables.put("token", "123456");
        variables.put("slugId", SECRET);
        context.getCarrier().setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, variables);

        assertThat(highCardinality(context)).containsEntry("path.ids", "teamId=42,id=7");
        assertThat(highCardinality(context).values()).noneMatch(value -> value.contains(SECRET));
    }

    @Test
    @DisplayName("path.ids: 数字の ID が無ければ属性を付けない")
    void 数字のIDが無ければpathIdsを付けない() {
        ServerRequestObservationContext context = context("/x");
        context.setPathPattern("/api/v1/invite/{token}");
        context.getCarrier().setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("token", SECRET));

        assertThat(highCardinality(context)).containsOnlyKeys("http.url");
    }

    @Test
    @DisplayName("低カーディナリティ（Prometheus のタグになる側）は既定の convention と完全に同じ")
    void 低カーディナリティは既定と同じ() {
        ServerRequestObservationContext context = context("/api/v1/teams/42");
        context.setPathPattern("/api/v1/teams/{teamId}");
        context.getCarrier().setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("teamId", "42"));

        assertThat(convention.getLowCardinalityKeyValues(context))
                .containsExactlyElementsOf(
                        new DefaultServerRequestObservationConvention().getLowCardinalityKeyValues(context));
    }

    private static ServerRequestObservationContext context(String uri) {
        return new ServerRequestObservationContext(new MockHttpServletRequest("GET", uri), new MockHttpServletResponse());
    }

    private Map<String, String> highCardinality(ServerRequestObservationContext context) {
        Map<String, String> values = new LinkedHashMap<>();
        for (KeyValue keyValue : convention.getHighCardinalityKeyValues(context)) {
            values.put(keyValue.getKey(), keyValue.getValue());
        }
        return values;
    }
}
