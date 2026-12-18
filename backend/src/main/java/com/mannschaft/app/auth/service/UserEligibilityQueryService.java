package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * 「有効なユーザー」の読み取り専用の公開窓口（CMP-261008-1704 軍議案 §1.3 / §2.2）。
 *
 * <p>有効の定義は {@code status = ACTIVE} かつ {@code deleted_at IS NULL} の一本だけで、
 * {@link UserRowLockService#lockAll} が {@code ACTIVE} を返す条件と同一である（AC-22c が全 UserStatus × deleted_at の
 * 組み合わせで一致を固定する）。退会申請中・物理削除済み・FROZEN・ARCHIVED・DECEASED・RELOCATED・承認待ちは有効でない。
 * auth の Repository だけを使い、書き込み・ロックはしない（{@code FollowBatchService} の読み取り専用境界の推移先）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserEligibilityQueryService {

    private final UserRepository userRepository;

    /**
     * {@code userIds} のうち有効なユーザーだけを 1 本の SQL で返す。{@code null} 要素は無視し、空なら照会しない。
     *
     * @param userIds 対象（{@code null} 要素可）
     * @return 有効なユーザーの集合（{@code null} は返さない）
     */
    public Set<Long> findEligibleUserIds(Collection<Long> userIds) {
        if (userIds == null) {
            return Set.of();
        }
        Set<Long> ids = new HashSet<>();
        for (Long id : userIds) {
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(userRepository.findEligibleIds(ids));
    }
}
