package com.mannschaft.app.social.announcement;

import jakarta.persistence.Tuple;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 統合インボックス（F04.11）の ANNOUNCEMENT ソース用の読み取り窓口（CMP-270101-0901）。
 *
 * <p>複数スコープのお知らせを、スコープごとではなく「種別 × 閲覧できる可視性の集合」ごとにまとめて読む（SQL の本数が所属数・
 * 件数に比例しない）。可視性の条件は一覧（{@link AnnouncementFeedQueryRepository#findByScope}）と同じ定数を使う。課金の判定は
 * 呼び出し側が行う。</p>
 */
@Service
@RequiredArgsConstructor
public class AnnouncementInboxQueryService {

    /** 1 本の IN 句に渡す最大件数。 */
    private static final int CHUNK_SIZE = 1000;

    private static final Comparator<AnnouncementRow> ROW_ORDER =
            Comparator.comparingInt((AnnouncementRow r) -> priorityRank(r.priority()))
                    .thenComparing(AnnouncementRow::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(AnnouncementRow::id, Comparator.reverseOrder());

    private final AnnouncementFeedQueryRepository feedQueryRepository;
    private final AnnouncementReadStatusRepository readStatusRepository;

    /** 所属スコープと、そこでの閲覧者ロール名（{@link AnnouncementVisibility#allowedFor} に渡す値）。 */
    public record ScopeAccess(AnnouncementScopeType scopeType, Long scopeId, String viewerRoleName) {
    }

    /** 判定用の行（題名・抜粋は持たない）。{@code createdAt} は行の壁時計を UTC オフセットで瞬間にしたもの。 */
    public record AnnouncementRow(Long id, AnnouncementScopeType scopeType, Long scopeId, String sourceType,
                                  Long sourceId, String priority, Instant createdAt) {
    }

    /** 表示する中身。 */
    public record AnnouncementContent(Long id, AnnouncementScopeType scopeType, Long scopeId, String title,
                                      String excerpt) {
    }

    /**
     * 所属スコープで可視なお知らせの判定用の行を、全スコープの合計で、優先度の高い順 → 新しい順に最大 {@code limit} 件返す。
     */
    public List<AnnouncementRow> findRows(Collection<ScopeAccess> scopes, int limit) {
        List<AnnouncementRow> rows = new ArrayList<>();
        forEachScopeGroup(scopes, (type, visibilities, scopeIds) ->
                feedQueryRepository.findInboxRows(type, scopeIds, visibilities, limit).stream()
                        .map(AnnouncementInboxQueryService::toRow).forEach(rows::add));
        rows.sort(ROW_ORDER);
        return rows.size() > limit ? List.copyOf(rows.subList(0, limit)) : rows;
    }

    /** 指定したお知らせのうち、いまも所属スコープで可視なものの中身。 */
    public List<AnnouncementContent> findContents(Collection<ScopeAccess> scopes, Collection<Long> feedIds) {
        List<AnnouncementContent> contents = new ArrayList<>();
        forEachScopeGroup(scopes, (type, visibilities, scopeIds) ->
                feedQueryRepository.findInboxContents(type, scopeIds, visibilities, feedIds).stream()
                        .map(t -> new AnnouncementContent(t.get("id", Long.class),
                                t.get("scopeType", AnnouncementScopeType.class), t.get("scopeId", Long.class),
                                t.get("title", String.class), t.get("excerpt", String.class)))
                        .forEach(contents::add));
        return contents;
    }

    /** 本人が既読にしたお知らせの ID。 */
    public Set<Long> findReadIds(Long userId, List<Long> feedIds) {
        Set<Long> readIds = new HashSet<>();
        for (List<Long> chunk : chunks(feedIds)) {
            readStatusRepository.findByUserIdAndAnnouncementFeedIdIn(userId, chunk)
                    .forEach(read -> readIds.add(read.getAnnouncementFeedId()));
        }
        return readIds;
    }

    @FunctionalInterface
    private interface ScopeGroupReader {
        void read(AnnouncementScopeType type, Set<String> visibilities, List<Long> scopeIds);
    }

    private record GroupKey(AnnouncementScopeType type, Set<String> visibilities) {
    }

    /** 同じ種別・同じ可視性集合のスコープをまとめ、IN 句の上限ごとに読む。可視性集合が空のスコープは読まない。 */
    private static void forEachScopeGroup(Collection<ScopeAccess> scopes, ScopeGroupReader reader) {
        Map<GroupKey, List<Long>> groups = new LinkedHashMap<>();
        for (ScopeAccess scope : scopes) {
            Set<String> visibilities = AnnouncementVisibility.allowedFor(scope.viewerRoleName());
            if (!visibilities.isEmpty()) {
                groups.computeIfAbsent(new GroupKey(scope.scopeType(), visibilities), key -> new ArrayList<>())
                        .add(scope.scopeId());
            }
        }
        groups.forEach((key, ids) ->
                chunks(ids).forEach(chunk -> reader.read(key.type(), key.visibilities(), chunk)));
    }

    private static List<List<Long>> chunks(List<Long> ids) {
        List<List<Long>> chunks = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += CHUNK_SIZE) {
            chunks.add(ids.subList(from, Math.min(from + CHUNK_SIZE, ids.size())));
        }
        return chunks;
    }

    private static AnnouncementRow toRow(Tuple t) {
        AnnouncementSourceType sourceType = t.get("sourceType", AnnouncementSourceType.class);
        LocalDateTime createdAt = t.get("createdAt", LocalDateTime.class);
        return new AnnouncementRow(t.get("id", Long.class), t.get("scopeType", AnnouncementScopeType.class),
                t.get("scopeId", Long.class), sourceType != null ? sourceType.name() : null,
                t.get("sourceId", Long.class), t.get("priority", String.class),
                createdAt != null ? createdAt.toInstant(ZoneOffset.UTC) : null);
    }

    private static int priorityRank(String priority) {
        return "URGENT".equals(priority) ? 0 : "IMPORTANT".equals(priority) ? 1 : 2;
    }
}
