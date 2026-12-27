package com.mannschaft.app.social.announcement;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.bulletin.service.BulletinReadFacade;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class AnnouncementPreviewAuthorLookupTest {
    @Mock private BulletinReadFacade bulletin;
    @Mock private TeamService team;
    @Mock private AnnouncementWithdrawnAuthorIds oldLookup;
    @InjectMocks private AnnouncementPreviewSourceService service;

    @Test
    void normalAndDelegatedUseAlreadyResolvedAuthorWithoutSecondLookup() {
        var feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.TEAM).scopeId(10L)
                .sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(20L).build();
        var body = ThreadResponse.builder().body("本文").author(new ThreadResponse.AuthorDto(7L, "現役", null)).build();
        given(bulletin.getThread(ScopeType.TEAM, 10L, 20L, 1L)).willReturn(body);
        given(bulletin.getThreadDelegated(ScopeType.TEAM, 10L, 20L, 1L, "MEMBER")).willReturn(body);
        given(bulletin.listThreadAttachments(20L, 1L)).willReturn(List.of());
        var metadata = new AnnouncementPreviewSourceService.Metadata("FULL", null, "team", null);
        assertThat(service.full(feed, 1L, metadata).bulletinThread()).isSameAs(body);
        assertThat(service.fullDelegated(feed, 1L, "MEMBER").bulletinThread()).isSameAs(body);
        verifyNoInteractions(oldLookup);
    }
}
