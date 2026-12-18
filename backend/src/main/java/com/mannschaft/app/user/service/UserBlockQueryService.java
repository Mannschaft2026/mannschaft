package com.mannschaft.app.user.service;

import com.mannschaft.app.user.repository.UserBlockRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * ブロック関係の読み取り専用の公開窓口（CMP-261008-1704 軍議案 §2.2 / §2.3）。
 *
 * <p>user の Repository だけを使い、書き込み・ロックはしない。FOLLOWERS_ONLY の読取判定
 * （{@code FollowBatchService} の読み取り専用境界の推移先）と、フォロー時のブロック判定が使う。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserBlockQueryService {

    private final UserBlockRepository userBlockRepository;

    /**
     * {@code counterpartIds} のうち、viewer とどちら向きでも user_blocks の行がある相手を 1 本の SQL で返す。
     * viewer が {@code null}、または相手が空（{@code null} 要素だけを含む）なら照会しない。
     *
     * @param viewerUserId   閲覧者
     * @param counterpartIds 相手の集合（{@code null} 要素可）
     * @return ブロック関係のある相手の集合（{@code null} は返さない）
     */
    public Set<Long> findBlockedCounterparts(Long viewerUserId, Collection<Long> counterpartIds) {
        if (viewerUserId == null || counterpartIds == null) {
            return Set.of();
        }
        Set<Long> ids = new HashSet<>();
        for (Long id : counterpartIds) {
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(userBlockRepository.findBlockedCounterpartIds(viewerUserId, ids));
    }

    /**
     * {@code blockerId} が {@code blockedId} をブロックしているか（向きを区別する）。
     *
     * @param blockerId ブロックしている側
     * @param blockedId ブロックされている側
     * @return ブロックしていれば {@code true}
     */
    public boolean isBlocking(Long blockerId, Long blockedId) {
        return userBlockRepository.existsByBlockerIdAndBlockedId(blockerId, blockedId);
    }
}
