package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.social.announcement.adapter.AnnouncementChannelAdapter;
import com.mannschaft.app.social.announcement.adapter.AnnouncementChannelAdapterRegistry;
import com.mannschaft.app.social.announcement.audience.ResolvedBroadcastAudience;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * CMP-261206-0224: 宛先を絞った組織のアンケート告知の push に、告知のトランザクションの外で解決済みの
 * 組織 slug（{@link ResolvedBroadcastAudience#pushScopeSlug()}）をそのまま載せる（tx の中で他ドメインを引かない。D-3T）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementBroadcastService 告知 push の遷移先 slug（CMP-261206-0224）")
class AnnouncementBroadcastServicePushLinkTest {

    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 4L;
    private static final Long CONTENT_ID = 9L;
    private static final Long FEED_ID = 77L;

    @Mock private AnnouncementFeedService announcementFeedService;
    @Mock private AnnouncementChannelAdapterRegistry adapterRegistry;
    @Mock private AnnouncementRangeTemplateRepository templateRepository;
    @Mock private AccessControlService accessControlService;
    @Mock private AnnouncementPushEnqueuer pushEnqueuer;
    @Mock private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @Mock private ScopeLifecycleLockService scopeLocks;

    private AnnouncementBroadcastService service;

    @BeforeEach
    void setUp() {
        service = new AnnouncementBroadcastService(announcementFeedService, adapterRegistry, templateRepository,
                accessControlService, new ObjectMapper(), pushEnqueuer, scopeContentAccessGate, scopeLocks);
        com.mannschaft.app.support.test.ScopeContentAccessGateDelegation.delegateTo(scopeContentAccessGate, accessControlService);
        given(accessControlService.isAdminOrAbove(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        AnnouncementChannelAdapter adapter = mock(AnnouncementChannelAdapter.class);
        given(adapter.getSourceType()).willReturn(AnnouncementSourceType.SURVEY);
        given(adapter.createContent(any(), anyString(), anyLong(), anyString(), anyLong(), anyBoolean()))
                .willReturn(CONTENT_ID);
        given(adapterRegistry.getAdapter(AnnouncementChannel.SURVEY)).willReturn(adapter);
        AnnouncementFeedEntity feed = mock(AnnouncementFeedEntity.class);
        given(feed.getId()).willReturn(FEED_ID);
        given(announcementFeedService.createFromBroadcast(
                any(), anyLong(), any(), anyLong(), anyLong(), anyString(), any(), any(), any(), any()))
                .willReturn(feed);
    }

    private AnnouncementPushEnqueuer.NarrowedAnnouncementPush broadcastWith(String pushScopeSlug) {
        ResolvedBroadcastAudience audience = new ResolvedBroadcastAudience(
                ResolvedBroadcastAudience.Mode.TEAMS, List.of(1L), List.of(), false, Map.of(), List.of(1L), 0,
                null, true, pushScopeSlug, List.of());
        BroadcastRequest req = BroadcastRequest.builder()
                .channel(AnnouncementChannel.SURVEY)
                .targetRole(AnnouncementVisibility.MEMBERS_AND_ABOVE)
                .targetTeamIds(List.of(1L))
                .content(AnnouncementContentRequest.builder().title("題名").build())
                .callerUserId(USER_ID)
                .scopeType("ORGANIZATION")
                .scopeId(ORG_ID)
                .audience(audience)
                .build();

        service.broadcast(req);

        ArgumentCaptor<AnnouncementPushEnqueuer.NarrowedAnnouncementPush> push =
                ArgumentCaptor.forClass(AnnouncementPushEnqueuer.NarrowedAnnouncementPush.class);
        verify(pushEnqueuer).enqueue(push.capture());
        return push.getValue();
    }

    @Test
    @DisplayName("解決済みの組織 slug を push に載せる")
    void slugを載せる() {
        assertThat(broadcastWith("s-c6151c64").organizationSlug()).isEqualTo("s-c6151c64");
    }

    @Test
    @DisplayName("slug が解決できていなければ null のまま載せる（内部 ID で代用しない）")
    void slug不明はnull() {
        assertThat(broadcastWith(null).organizationSlug()).isNull();
    }
}
