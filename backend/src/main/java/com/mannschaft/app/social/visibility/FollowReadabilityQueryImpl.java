package com.mannschaft.app.social.visibility;

import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.user.service.UserBlockQueryService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@link FollowBatchService} の唯一の具象実装（CMP-261008-1704 軍議案 §2.2）。
 *
 * <p>viewer が FOLLOWERS_ONLY を読める作者は、次をすべて満たす作者に限る。</p>
 * <ul>
 *   <li>viewer→author の USER→USER フォロー行がある（social: {@link FollowRepository#findFollowedUserIds}）</li>
 *   <li>どちら向きにも user_blocks の行が無い（user: {@link UserBlockQueryService#findBlockedCounterparts}）</li>
 *   <li>viewer・author の両端が有効（auth: {@link UserEligibilityQueryService#findEligibleUserIds}。
 *       {@code status = ACTIVE} かつ {@code deleted_at IS NULL}）</li>
 * </ul>
 *
 * <p><b>{@code @Transactional} を付けない。</b>D-3T の入口にしないためで、呼出元の取引（cms の readOnly など）の中で動く。
 * 他ドメインへの読み取りは、各ドメインの readOnly な公開 Service を経由する（読み取り専用であることは
 * {@code ScopeContentAccessGateReadOnlyArchTest} が IF から本実装へ展開して推移的に検査する）。
 * 照会はフォロー・ブロック・有効ユーザーの各 1 本までで、失敗は握りつぶさずに伝播させる。</p>
 */
@Component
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

    /** 一括版 {@link #findReadableAuthorIds} に委譲する（判定条件を二重に持たない）。 */
    @Override
    public boolean isFollower(Long viewerUserId, Long authorUserId) {
        if (viewerUserId == null || authorUserId == null) {
            return false;
        }
        return findReadableAuthorIds(viewerUserId, List.of(authorUserId)).contains(authorUserId);
    }

    @Override
    public Set<Long> findReadableAuthorIds(Long viewerUserId, Collection<Long> authorUserIds) {
        if (viewerUserId == null || authorUserIds == null) {
            return Set.of();
        }
        Set<Long> authors = new LinkedHashSet<>();
        for (Long author : authorUserIds) {
            if (author != null) {
                authors.add(author);
            }
        }
        if (authors.isEmpty()) {
            return Set.of();
        }

        Set<Long> candidates = new HashSet<>(followRepository.findFollowedUserIds(viewerUserId, authors));
        candidates.retainAll(authors);
        if (candidates.isEmpty()) {
            return Set.of();
        }
        candidates.removeAll(userBlockQueryService.findBlockedCounterparts(viewerUserId, candidates));
        if (candidates.isEmpty()) {
            return Set.of();
        }

        List<Long> endpoints = new ArrayList<>(candidates.size() + 1);
        endpoints.add(viewerUserId);
        endpoints.addAll(candidates);
        Set<Long> eligible = userEligibilityQueryService.findEligibleUserIds(endpoints);
        if (!eligible.contains(viewerUserId)) {
            return Set.of();
        }
        candidates.retainAll(eligible);
        return Set.copyOf(candidates);
    }
}
