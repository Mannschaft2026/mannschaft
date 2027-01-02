package com.mannschaft.app.role.service;

import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 単発所属・ロール判定と同じ直接所属・DB priority を返す。 */
@Service
@RequiredArgsConstructor
public class PaymentDirectEligibilityQuery {
    private final UserRoleRepository roles;
    private final RoleRepository roleDefinitions;
    public record Key(Long userId, String scopeType, Long scopeId) { }
    public record State(boolean membership, boolean memberRole) { }
    public Map<Key, State> find(Collection<Long> users, Set<Long> teams, Set<Long> organizations) {
        if (users.isEmpty() || (teams.isEmpty() && organizations.isEmpty())) return Map.of();
        var memberPriority = roleDefinitions.findByName("MEMBER").map(r -> r.getPriority()).orElse(null);
        Map<Key, State> result = new HashMap<>();
        for (var row : roles.findPaymentDirectRoleRows(users, teams.isEmpty() ? Set.of(-1L) : teams,
                organizations.isEmpty() ? Set.of(-1L) : organizations)) {
            var key = new Key(row.getUserId(), row.getScopeType(), row.getScopeId());
            var old = result.getOrDefault(key, new State(false, false));
            boolean hasMembership = row.getMembership() != null && row.getMembership() != 0;
            boolean hasMemberRole = memberPriority != null && row.getActiveUser() != null && row.getActiveUser() != 0
                    && row.getPriority() != null && row.getPriority() <= memberPriority;
            result.put(key, new State(old.membership() || hasMembership, old.memberRole() || hasMemberRole));
        }
        return result;
    }
}
