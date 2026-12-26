package com.mannschaft.app.favorite.resolver.impl;

import com.mannschaft.app.favorite.FavoriteEntityType;
import com.mannschaft.app.favorite.dto.FavoriteEntityMetaDto;
import com.mannschaft.app.favorite.dto.FavoriteEntityStatus;
import com.mannschaft.app.favorite.resolver.FavoriteEntityResolver;
import com.mannschaft.app.knowledgebase.dto.KbPageReference;
import com.mannschaft.app.knowledgebase.service.KbPageReferenceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ナレッジベースページお気に入りのResolver実装。
 *
 * <p>閲覧できるかの判定（組織・チームの在籍、公開状態、アクセスレベル）はナレッジベース側の
 * {@link KbPageReferenceService} に委ね、返ってこなかったページは題名を出さず UNAVAILABLE にする。</p>
 */
@Component
@RequiredArgsConstructor
public class KbPageFavoriteResolver implements FavoriteEntityResolver {

    private final KbPageReferenceService kbPageReferenceService;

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

        for (KbPageReference page : kbPageReferenceService.findVisible(idMapping.keySet(), currentUserId)) {
            String entityId = idMapping.get(page.id());
            String scopePath = "ORGANIZATION".equals(page.scopeType()) ? "/organizations/" : "/teams/";
            result.put(entityId, new FavoriteEntityMetaDto(
                    entityId,
                    FavoriteEntityType.KB_PAGE,
                    page.title(),
                    null,  // KBページはアイコンなし
                    scopePath + page.scopeId() + "/kb?page=" + page.id(),
                    page.canEdit(),
                    FavoriteEntityStatus.AVAILABLE
            ));
        }
        // 不在・論理削除済み・閲覧できないページは区別せず UNAVAILABLE
        idMapping.values().forEach(entityId -> result.putIfAbsent(
                entityId, FavoriteEntityMetaDto.unavailable(entityId, FavoriteEntityType.KB_PAGE)));

        return result;
    }
}
