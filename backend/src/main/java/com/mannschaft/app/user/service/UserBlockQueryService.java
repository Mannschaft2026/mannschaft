package com.mannschaft.app.user.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Set;

/**
 * 試練スタブ（CMP-261008-1704）: ブロック関係の読み取り専用の公開窓口（軍議案 §2.2）。実装は BE①。
 */
@Service
@Transactional(readOnly = true)
public class UserBlockQueryService {

    /**
     * {@code counterpartIds} のうち、viewer とどちら向きでも user_blocks の行がある相手を 1 本の SQL で返す。
     *
     * @param viewerUserId   閲覧者
     * @param counterpartIds 相手の集合
     * @return ブロック関係のある相手の集合
     */
    public Set<Long> findBlockedCounterparts(Long viewerUserId, Collection<Long> counterpartIds) {
        throw new UnsupportedOperationException("試練スタブ: CMP-261008-1704 BE① が実装する");
    }
}
