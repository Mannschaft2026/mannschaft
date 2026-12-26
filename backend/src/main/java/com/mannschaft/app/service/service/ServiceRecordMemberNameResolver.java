package com.mannschaft.app.service.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.service.dto.ServiceRecordResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * サービス記録の応答に対象者の実名（{@code memberName}）を入れる。
 *
 * <p>利用者は別ドメインなので、{@link ServiceRecordService} のトランザクションの外（応答を組み立てた後）で解決する
 * （業務トランザクションから他ドメインの Repository へ届かせない。D-3T）。1 ページ分を 1 回の照会でまとめて引く。
 * 利用者が居なければ null のまま。</p>
 */
@Component
@RequiredArgsConstructor
public class ServiceRecordMemberNameResolver {

    private final NameResolverService nameResolverService;

    public ServiceRecordResponse withMemberName(ServiceRecordResponse response) {
        return fill(response, nameResolverService.resolveUserFullNames(List.of(response.getMemberUserId())));
    }

    public Page<ServiceRecordResponse> withMemberNames(Page<ServiceRecordResponse> page) {
        Map<Long, String> names = nameResolverService.resolveUserFullNames(
                page.getContent().stream().map(ServiceRecordResponse::getMemberUserId).distinct().toList());
        return page.map(response -> fill(response, names));
    }

    private static ServiceRecordResponse fill(ServiceRecordResponse response, Map<Long, String> names) {
        return response.toBuilder().memberName(names.get(response.getMemberUserId())).build();
    }
}
