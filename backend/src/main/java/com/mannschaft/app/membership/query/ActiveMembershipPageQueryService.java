package com.mannschaft.app.membership.query;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** 通常名簿と同じ有効在籍者を、安定したページ単位で返す所属ドメインの照会窓口。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ActiveMembershipPageQueryService {

    private final MembershipRepository membershipRepository;

    /** アーカイブ済み・GDPR マスキング済みを除いたチーム在籍者 ID のページ。 */
    public Page<Long> findActiveTeamUserIds(Long teamId, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size);
        // Spring Data JPA は offset を内部で int に落とす。到達不能な巨大ページは、総数を保った空ページとして返す。
        if ((long) page * size > Integer.MAX_VALUE) {
            return new PageImpl<>(List.of(), pageable,
                    membershipRepository.countActiveDistinctUserIdsByScope(ScopeType.TEAM, teamId));
        }
        return membershipRepository.findPageOfActiveDistinctUserIdsByScope(
                ScopeType.TEAM, teamId, pageable);
    }
}
