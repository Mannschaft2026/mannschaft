package com.mannschaft.app.cms.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.dto.BlogSeriesResponse;
import com.mannschaft.app.cms.dto.RevisionResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 版の履歴の {@code editorId}・シリーズの {@code createdBy} から、退会者の旧ユーザー ID を外す（CMP-261218-1621 PR3）。
 *
 * <p>退会者 = users 行が無い（パージ済み）／{@code deleted_at} あり（受付中）／ID 0。凍結等の未退会ユーザーは対象外。
 * DB の作者列は孤児 ID のまま残し、API の応答でだけ返さない（V104.001・F19.1 §11.1）。</p>
 *
 * <p><b>{@code @Transactional} を付けない</b>: 本クラスは controller（TX の外）から呼ぶ。TX を張る cms の Service の中から
 * auth の窓口を呼ぶと cms のトランザクションが auth の Repository まで越境する（D-3T）ため、本体を読み終えた後の別段で
 * 照会する。照会はページ（返却一覧）単位で最大 1 回（{@link UserStatusLookupService#findDisplayNames}）、
 * 全 null・0 のときは照会しない。照会の例外は握りつぶさず伝播させる。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogWithdrawnUserIdMasker {

    private final UserStatusLookupService userStatusLookupService;

    /** 版の一覧の退会者の editorId を null にした一覧を返す。 */
    public List<RevisionResponse> maskRevisions(List<RevisionResponse> revisions) {
        Set<Long> active = activeIds(revisions.stream().map(RevisionResponse::getEditorId).toList());
        return revisions.stream()
                .map(r -> keep(r.getEditorId(), active) ? r : new RevisionResponse(
                        r.getId(), r.getRevisionNumber(), r.getTitle(), null,
                        r.getChangeSummary(), r.getCreatedAt()))
                .collect(Collectors.toList());
    }

    /** シリーズ一覧の退会者の createdBy を null にした一覧を返す。 */
    public List<BlogSeriesResponse> maskSeriesList(List<BlogSeriesResponse> series) {
        Set<Long> active = activeIds(series.stream().map(BlogSeriesResponse::getCreatedBy).toList());
        return series.stream().map(s -> maskSeries(s, active)).collect(Collectors.toList());
    }

    /**
     * 作成者が有効（users 行があり deleted_at なし）か、または ID が null・0 以下（照会不要）かを返す。
     *
     * <p>シリーズ更新のように「書き込み TX が確定した後に照会が失敗すると、更新は確定済みなのに応答が 500」になる経路では、
     * 更新の前（TX の外）にこれで判定を済ませ、結果を {@link #maskSeries(BlogSeriesResponse, boolean)} へ渡す。
     * null・0 以下は {@code maskSeries} 側で null として扱うため、照会しない。</p>
     */
    public boolean isActiveCreator(Long userId) {
        if (userId == null || userId <= 0) {
            return false;
        }
        return !activeIds(java.util.Collections.singletonList(userId)).isEmpty();
    }

    /** 事前に判定した作成者の有効性（{@link #isActiveCreator}）で、シリーズ 1 件の createdBy を null にして返す。照会しない。 */
    public BlogSeriesResponse maskSeries(BlogSeriesResponse series, boolean creatorActive) {
        if (creatorActive || series.getCreatedBy() == null) {
            return series;
        }
        return maskSeries(series, Set.of());
    }

    private BlogSeriesResponse maskSeries(BlogSeriesResponse s, Set<Long> active) {
        if (keep(s.getCreatedBy(), active)) {
            return s;
        }
        return new BlogSeriesResponse(s.getId(), s.getTeamId(), s.getOrganizationId(), s.getName(),
                s.getDescription(), null, s.getPostCount(), s.getCreatedAt(), s.getUpdatedAt());
    }

    private static boolean keep(Long userId, Set<Long> active) {
        return userId == null || active.contains(userId);
    }

    /** 有効（users 行があり deleted_at なし）な ID の集合。null・0 以下しか無ければ照会しない。 */
    private Set<Long> activeIds(Collection<Long> ids) {
        Set<Long> candidates = ids.stream().filter(id -> id != null && id > 0).collect(Collectors.toSet());
        if (candidates.isEmpty()) {
            return Set.of();
        }
        return userStatusLookupService.findDisplayNames(candidates).keySet();
    }
}
