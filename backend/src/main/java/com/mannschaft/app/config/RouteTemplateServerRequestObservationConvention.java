package com.mannschaft.app.config;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;

/**
 * 分散トレースの {@code http.url} に生の URI を入れず、ルートのひな形だけを入れる（CMP-261227-0802）。
 *
 * <p>既定の実装は生の URI を入れるため、LINE Webhook の合言葉や招待トークンが平文で外へ送られる。
 * ひな形が無いとき（要求の開始時、405 など）は、{@link RequestLoggingFilter} のログと同じく
 * 全セグメントを固定記号に置き換える。キー名は既定と同じ {@code http.url} のままにする（変えると開始時の値が span に残る）。</p>
 *
 * <p>秘密 URL の表 {@link com.mannschaft.app.common.security.CapabilityUrlPaths} は使わない。
 * 表は FE のページのルートだけで API を含まず、足し忘れた URL がそのまま漏れるため。</p>
 */
@Component
public class RouteTemplateServerRequestObservationConvention extends DefaultServerRequestObservationConvention {

    private static final String HTTP_URL = "http.url";

    /** 数字の ID の path 変数。値の種類が多く Prometheus の時系列が増えるため、低カーディナリティ側には足さない。 */
    private static final String PATH_IDS = "path.ids";

    @Override
    protected KeyValue httpUrl(ServerRequestObservationContext context) {
        HttpServletRequest request = context.getCarrier();
        if (request == null) {
            return super.httpUrl(context);
        }
        String pattern = context.getPathPattern();
        return KeyValue.of(HTTP_URL,
                pattern != null ? pattern : RequestLoggingFilter.maskSegments(request.getRequestURI()));
    }

    @Override
    public KeyValues getHighCardinalityKeyValues(ServerRequestObservationContext context) {
        KeyValues keyValues = super.getHighCardinalityKeyValues(context);
        HttpServletRequest request = context.getCarrier();
        String pathIds = request == null ? "" : RequestLoggingFilter.numericPathVariables(request);
        return pathIds.isEmpty() ? keyValues : keyValues.and(PATH_IDS, pathIds);
    }
}
