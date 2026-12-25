package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.NameResolverService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 予定コメントのメンション候補の表示情報をまとめて引く部品（F03.16 §4.4）。
 *
 * <p>投稿者名の判定（{@code ScopedAuthorResolver}）とは別物。候補は呼び出し側が母集団と可視性で
 * 絞り済みで、ここは名前とアバターを引くだけ。コメントの投稿者表示には使わないこと
 * （在籍を見ないため）。</p>
 *
 * <p>{@code auth} ドメインの {@code UserRepository} を直接注入せず、{@code common} の
 * {@link NameResolverService} 経由で引く（D-1 / D-5 ArchUnit 準拠）。</p>
 */
@Component
@RequiredArgsConstructor
class ScheduleMentionCandidateLoader {

    private final NameResolverService nameResolverService;

    Map<Long, Candidate> load(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> displayNames = nameResolverService.resolveUserDisplayNames(ids);
        Map<Long, String> avatarUrls = nameResolverService.resolveUserAvatarUrls(ids);
        Map<Long, Candidate> map = new LinkedHashMap<>();
        for (Map.Entry<Long, String> e : displayNames.entrySet()) {
            map.put(e.getKey(), new Candidate(e.getKey(), e.getValue(), avatarUrls.get(e.getKey())));
        }
        return map;
    }

    /** 候補の表示用サマリ。 */
    record Candidate(Long userId, String displayName, String avatarUrl) {
    }
}
