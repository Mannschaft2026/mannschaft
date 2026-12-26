package com.mannschaft.app.common.i18n;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

/** 共有記録の作者をページ単位で照会する。null と負数は既存の意味を保つ。 */
@Service
@RequiredArgsConstructor
public class SharedAuthorWithdrawalLookup {
    private final UserStatusLookupService userStatusLookupService;

    public Set<Long> findWithdrawn(Collection<Long> authorIds) {
        Set<Long> ids = authorIds.stream().filter(id -> id != null && id > 0).collect(Collectors.toSet());
        Set<Long> withdrawn = new HashSet<>();
        if (authorIds.contains(0L)) {
            withdrawn.add(0L);
        }
        if (!ids.isEmpty()) {
            Set<Long> existing = userStatusLookupService.filterExisting(ids);
            Set<Long> missing = new HashSet<>(ids);
            missing.removeAll(existing);
            withdrawn.addAll(missing);
        }
        return withdrawn;
    }
}
