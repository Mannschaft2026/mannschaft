package com.mannschaft.app.favorite.resolver.impl;

import com.mannschaft.app.favorite.dto.FavoriteEntityMetaDto;
import com.mannschaft.app.favorite.dto.FavoriteEntityStatus;
import com.mannschaft.app.knowledgebase.dto.KbPageReference;
import com.mannschaft.app.knowledgebase.service.KbPageReferenceService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@link KbPageFavoriteResolver} の単体テスト（リンク先は slug・slug は一括取得）。 */
@ExtendWith(MockitoExtension.class)
class KbPageFavoriteResolverTest {

    private static final Long USER_ID = 100L;

    @Mock private KbPageReferenceService kbPageReferenceService;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @InjectMocks private KbPageFavoriteResolver resolver;

    @Test
    @DisplayName("リンク先は slug で組み立て、slug はスコープの種類ごとに 1 回で引く")
    void slugを一括で引く() {
        when(kbPageReferenceService.findVisible(anyCollection(), eq(USER_ID)))
                .thenReturn(List.of(page(45L, "TEAM", 1L), page(46L, "TEAM", 2L),
                        page(50L, "ORGANIZATION", 4L), page(51L, "ORGANIZATION", 4L)));
        when(teamService.getSlugsByIds(Set.of(1L, 2L))).thenReturn(Map.of(1L, "team-a", 2L, "team-b"));
        when(organizationService.getSlugsByIds(Set.of(4L))).thenReturn(Map.of(4L, "org-a"));

        Map<String, FavoriteEntityMetaDto> result = resolver.resolveAll(List.of("45", "46", "50", "51"), USER_ID);

        assertThat(result.get("45").pageUrl()).isEqualTo("/teams/team-a/kb?page=45");
        assertThat(result.get("46").pageUrl()).isEqualTo("/teams/team-b/kb?page=46");
        assertThat(result.get("50").pageUrl()).isEqualTo("/organizations/org-a/kb?page=50");
        assertThat(result.get("51").pageUrl()).isEqualTo("/organizations/org-a/kb?page=51");
        verify(teamService).getSlugsByIds(Set.of(1L, 2L));
        verify(organizationService).getSlugsByIds(Set.of(4L));
    }

    @Test
    @DisplayName("slug が引けない項目は題名を出さず UNAVAILABLE。無い種類のスコープは問い合わせない")
    void slugが無ければ利用不可() {
        when(kbPageReferenceService.findVisible(anyCollection(), eq(USER_ID)))
                .thenReturn(List.of(page(45L, "TEAM", 1L)));
        when(teamService.getSlugsByIds(Set.of(1L))).thenReturn(Map.of());

        FavoriteEntityMetaDto meta = resolver.resolveAll(List.of("45"), USER_ID).get("45");

        assertThat(meta.status()).isEqualTo(FavoriteEntityStatus.UNAVAILABLE);
        assertThat(meta.displayName()).isNull();
        assertThat(meta.pageUrl()).isNull();
        verifyNoInteractions(organizationService);
    }

    private static KbPageReference page(Long id, String scopeType, Long scopeId) {
        return new KbPageReference(id, "題名" + id, scopeType, scopeId, false);
    }
}
