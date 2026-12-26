package com.mannschaft.app.favorite.resolver.impl;

import com.mannschaft.app.favorite.FavoriteEntityType;
import com.mannschaft.app.favorite.dto.FavoriteEntityMetaDto;
import com.mannschaft.app.favorite.dto.FavoriteEntityStatus;
import com.mannschaft.app.favorite.resolver.FavoriteEntityResolver;
import com.mannschaft.app.knowledgebase.dto.KbPageReference;
import com.mannschaft.app.knowledgebase.service.KbPageReferenceService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ナレッジベースページお気に入りのResolver実装。
 *
 * <p>閲覧できるかの判定（組織・チームの在籍、公開状態、アクセスレベル）はナレッジベース側の
 * {@link KbPageReferenceService} に委ね、返ってこなかったページは題名を出さず UNAVAILABLE にする。</p>
 *
 * <p>リンク先はチーム・組織の slug で組み立てる（画面も API も数値 ID を受け付けない）。slug は公開 Service から
 * スコープの種類ごとに一括取得し、引けなかったページも UNAVAILABLE にする。</p>
 */
@Component
@RequiredArgsConstructor
public class KbPageFavoriteResolver implements FavoriteEntityResolver {

    private static final String ORGANIZATION = "ORGANIZATION";

    private final KbPageReferenceService kbPageReferenceService;
    private final TeamService teamService;
    private final OrganizationService organizationService;

    @Override
    public FavoriteEntityType entityType() {
        return FavoriteEntityType.KB_PAGE;
    }

    @Override
    public Map<String, FavoriteEntityMetaDto> resolveAll(List<String> entityIds, Long currentUserId) {
        Map<Long, String> idMapping = new HashMap<>();
        Map<String, FavoriteEntityMetaDto> result = new HashMap<>();

        for (String entityId : entityIds) {
            try {
                idMapping.put(Long.parseLong(entityId), entityId);
            } catch (NumberFormatException e) {
                result.put(entityId, FavoriteEntityMetaDto.unavailable(entityId, FavoriteEntityType.KB_PAGE));
            }
        }

        List<KbPageReference> pages = kbPageReferenceService.findVisible(idMapping.keySet(), currentUserId);
        Map<Boolean, Set<Long>> scopeIds = pages.stream().collect(Collectors.partitioningBy(
                page -> ORGANIZATION.equals(page.scopeType()),
                Collectors.mapping(KbPageReference::scopeId, Collectors.toSet())));
        Map<Long, String> teamSlugs = scopeIds.get(false).isEmpty()
                ? Map.of() : teamService.getSlugsByIds(scopeIds.get(false));
        Map<Long, String> organizationSlugs = scopeIds.get(true).isEmpty()
                ? Map.of() : organizationService.getSlugsByIds(scopeIds.get(true));

        for (KbPageReference page : pages) {
            String entityId = idMapping.get(page.id());
            boolean organization = ORGANIZATION.equals(page.scopeType());
            String slug = (organization ? organizationSlugs : teamSlugs).get(page.scopeId());
            if (slug == null) {
                continue;
            }
            result.put(entityId, new FavoriteEntityMetaDto(
                    entityId,
                    FavoriteEntityType.KB_PAGE,
                    page.title(),
                    null,  // KBページはアイコンなし
                    (organization ? "/organizations/" : "/teams/") + slug + "/kb?page=" + page.id(),
                    page.canEdit(),
                    FavoriteEntityStatus.AVAILABLE
            ));
        }
        // 不在・論理削除済み・閲覧できないページ・slug が引けないページは区別せず UNAVAILABLE
        idMapping.values().forEach(entityId -> result.putIfAbsent(
                entityId, FavoriteEntityMetaDto.unavailable(entityId, FavoriteEntityType.KB_PAGE)));

        return result;
    }
}
