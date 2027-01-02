package com.mannschaft.app.role.service;

import com.mannschaft.app.role.repository.UserRoleRepository;
import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 組織配信母集団の単発判定と同じ根・利用者組を決済認可向けに取得する。 */
@Service
@RequiredArgsConstructor
public class PaymentOrgAudienceBatchQuery {
    private final UserRoleRepository roles;
    public record Pair(Long organizationId, Long userId) { }
    public Set<Pair> find(Set<Long> organizationIds, Collection<Long> userIds) {
        if (organizationIds.isEmpty() || userIds.isEmpty()) return Set.of();
        return roles.findOrgDistributionAudiencePairs(organizationIds, userIds, false, 32).stream()
                .map(row -> new Pair(row.getRootId(), row.getUserId())).collect(Collectors.toUnmodifiableSet());
    }
}
