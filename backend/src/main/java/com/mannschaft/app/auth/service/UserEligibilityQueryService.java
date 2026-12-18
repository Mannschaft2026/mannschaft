package com.mannschaft.app.auth.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Set;

/**
 * 試練スタブ（CMP-261008-1704）: 「有効なユーザー」（{@code status = ACTIVE} かつ {@code deleted_at IS NULL}。
 * {@link UserRowLockService#lockAll} が ACTIVE を返す条件と同一）の読み取り専用の公開窓口（軍議案 §1.3 / §2.2）。実装は BE①。
 */
@Service
@Transactional(readOnly = true)
public class UserEligibilityQueryService {

    /**
     * {@code userIds} のうち有効なユーザーだけを 1 本の SQL で返す。
     *
     * @param userIds 対象
     * @return 有効なユーザーの集合
     */
    public Set<Long> findEligibleUserIds(Collection<Long> userIds) {
        throw new UnsupportedOperationException("試練スタブ: CMP-261008-1704 BE① が実装する");
    }
}
