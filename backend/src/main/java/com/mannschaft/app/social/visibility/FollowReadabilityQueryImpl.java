package com.mannschaft.app.social.visibility;

import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.user.service.UserBlockQueryService;

import java.util.Collection;
import java.util.Set;

/**
 * 試練スタブ（CMP-261008-1704）: {@link FollowBatchService} の唯一の具象実装（軍議案 §2.2）。
 *
 * <p>実装は BE①。Bean 化（{@code @Component}）も実装時に行う（スタブの段階で Bean にすると、
 * 全 Resolver に未実装の SPI が配線されてしまうため付けない）。{@code @Transactional} は付けない（D-3T の入口にしない）。</p>
 */
public class FollowReadabilityQueryImpl implements FollowBatchService {

    private final FollowRepository followRepository;
    private final UserBlockQueryService userBlockQueryService;
    private final UserEligibilityQueryService userEligibilityQueryService;

    public FollowReadabilityQueryImpl(FollowRepository followRepository,
                                      UserBlockQueryService userBlockQueryService,
                                      UserEligibilityQueryService userEligibilityQueryService) {
        this.followRepository = followRepository;
        this.userBlockQueryService = userBlockQueryService;
        this.userEligibilityQueryService = userEligibilityQueryService;
    }

    @Override
    public boolean isFollower(Long viewerUserId, Long authorUserId) {
        throw new UnsupportedOperationException("試練スタブ: CMP-261008-1704 BE① が実装する");
    }

    @Override
    public Set<Long> findReadableAuthorIds(Long viewerUserId, Collection<Long> authorUserIds) {
        throw new UnsupportedOperationException("試練スタブ: CMP-261008-1704 BE① が実装する");
    }
}
