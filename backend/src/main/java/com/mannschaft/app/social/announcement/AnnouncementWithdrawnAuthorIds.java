package com.mannschaft.app.social.announcement;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * お知らせの応答から退会者の作者・作成者 ID を外すための照会部品（CMP-261218-1643）。
 *
 * <p>退会者 = users 行が無い（パージ済み）／論理削除済み（退会受付中）／ID 0。凍結は対象外。DB の孤児 ID は残し、
 * API の応答だけを null にする（退会取消後は自然に戻る）。</p>
 *
 * <p>照会は返却ページの ID をまとめて1回だけ行い、対象が全 null・0 なら照会しない。照会の例外は握りつぶさず伝播する
 * （旧 ID を素通しした応答を返さない）。本部品は {@code @Transactional} を持たず、取引の外（Controller 層）から呼ぶ
 * （D-3T: announcement の取引の中から auth を呼ばない）。</p>
 */
@Component
@RequiredArgsConstructor
public class AnnouncementWithdrawnAuthorIds {

    private final UserStatusLookupService userStatusLookupService;

    /**
     * 候補のうち未退会のユーザー ID の集合を返す（null・0 以下は除く。候補が無ければ照会しない）。
     *
     * @param candidateIds 返却ページの作者・作成者 ID（null・重複を含んでよい）
     * @return 未退会のユーザー ID の集合
     */
    public Set<Long> existingAmong(Collection<Long> candidateIds) {
        Set<Long> targets = candidateIds.stream()
                .filter(Objects::nonNull)
                .filter(id -> id > 0)
                .collect(Collectors.toSet());
        return targets.isEmpty() ? Set.of() : userStatusLookupService.filterExisting(targets);
    }

    /** 未退会なら ID をそのまま、退会者・null なら null を返す。 */
    public static Long keepIfExisting(Set<Long> existingIds, Long id) {
        return id != null && existingIds.contains(id) ? id : null;
    }
}
