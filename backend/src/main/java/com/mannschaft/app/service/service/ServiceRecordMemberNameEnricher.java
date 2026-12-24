package com.mannschaft.app.service.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.service.dto.ServiceRecordResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * サービス記録の応答に、対象者の表示名を付ける。
 *
 * <p>利用者は別ドメインなので、サービス記録のトランザクションの外（Controller）で呼ぶ。
 * 一覧はページ単位でまとめて引く（記録ごとに照会しない）。</p>
 */
@Component
@RequiredArgsConstructor
public class ServiceRecordMemberNameEnricher {

    private final NameResolverService nameResolverService;

    public Page<ServiceRecordResponse> enrich(Page<ServiceRecordResponse> page) {
        Map<Long, String> names = resolve(page.getContent());
        return page.map(response -> withName(response, names));
    }

    public ServiceRecordResponse enrich(ServiceRecordResponse response) {
        return withName(response, resolve(List.of(response)));
    }

    private Map<Long, String> resolve(List<ServiceRecordResponse> responses) {
        return nameResolverService.resolveUserDisplayNames(responses.stream()
                .map(ServiceRecordResponse::getMemberUserId).filter(Objects::nonNull).distinct().toList());
    }

    private static ServiceRecordResponse withName(ServiceRecordResponse response, Map<Long, String> names) {
        Long memberUserId = response.getMemberUserId();
        return response.toBuilder()
                .memberDisplayName(memberUserId == null ? null : names.get(memberUserId)).build();
    }
}
