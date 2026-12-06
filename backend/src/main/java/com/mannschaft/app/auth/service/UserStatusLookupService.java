package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 他ドメインがユーザー Entity や Repository に依存せず、有効状態・表示名を確認するための窓口。 */
@Service
@RequiredArgsConstructor
public class UserStatusLookupService {

    private final UserRepository userRepository;

    public boolean isActive(Long userId) {
        return userRepository.existsActiveById(userId);
    }

    /** 指定 ID のうち有効なユーザーの ID を 1 クエリで返す（null・0 以下は除く）。 */
    public java.util.Set<Long> filterActive(Collection<Long> userIds) {
        List<Long> ids = userIds.stream().filter(id -> id != null && id > 0).distinct().toList();
        if (ids.isEmpty()) {
            return new java.util.HashSet<>();
        }
        return new java.util.HashSet<>(userRepository.findActiveIdsByIdIn(ids));
    }

    /**
     * ユーザーが（論理削除されずに）存在するかを返す。状態（凍結等）は問わない。
     * 0 以下・null は存在しないものとして false を返す。
     */
    public boolean exists(Long userId) {
        return userId != null && userId > 0 && userRepository.findMemberSummaryById(userId).isPresent();
    }

    /**
     * 表示名を ID 一括で引く（1 クエリ）。論理削除済み・存在しない・0 以下の ID は結果に含めない。
     *
     * @param userIds 対象ユーザー ID（null・重複を含んでよい）
     * @return userId → 表示名（空なら空マップ）
     */
    public Map<Long, String> findDisplayNames(Collection<Long> userIds) {
        List<Long> ids = userIds.stream().filter(id -> id != null && id > 0).distinct().toList();
        if (ids.isEmpty()) {
            return new HashMap<>();
        }
        // users.display_name は NOT NULL。メソッド参照で取り出す（MemberSummary を直接呼ばない）
        return userRepository.findMemberSummariesByIds(ids).stream()
                .collect(Collectors.toMap(UserRepository.MemberSummary::getId,
                        UserRepository.MemberSummary::getDisplayName, (a, b) -> a, HashMap::new));
    }
}
