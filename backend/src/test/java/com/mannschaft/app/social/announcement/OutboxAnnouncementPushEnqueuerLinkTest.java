package com.mannschaft.app.social.announcement;

import com.mannschaft.app.notification.outbox.NotificationOutboxPayload;
import com.mannschaft.app.notification.outbox.NotificationOutboxPayloadCodec;
import com.mannschaft.app.social.repository.SocialNotificationOutboxRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * CMP-261206-0224: 宛先を絞った告知（アンケート）の push が指す遷移先。
 *
 * <p>FE のアンケート詳細は {@code scopeSlug} に slug しか受け付けない（内部 ID では
 * {@code GET /organizations/{id}/surveys} が 404 になり「アンケート情報を取得できませんでした」になる）。
 * そのため告知経路でも組織の slug を載せ、slug が無いときに内部 ID を入れてはならない。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OutboxAnnouncementPushEnqueuer 遷移先（CMP-261206-0224）")
class OutboxAnnouncementPushEnqueuerLinkTest {

    private static final Long ORG_ID = 4L;
    private static final Long SURVEY_ID = 9L;

    @Mock private SocialNotificationOutboxRepository outboxRepository;
    @Mock private NotificationOutboxPayloadCodec payloadCodec;
    @Mock private ApplicationEventPublisher eventPublisher;

    private OutboxAnnouncementPushEnqueuer enqueuer;

    @BeforeEach
    void setUp() {
        enqueuer = new OutboxAnnouncementPushEnqueuer(outboxRepository, payloadCodec, eventPublisher,
                Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC));
        given(payloadCodec.encode(any())).willReturn("{}");
    }

    private String actionUrlOf(String organizationSlug) {
        enqueuer.enqueue(new AnnouncementPushEnqueuer.NarrowedAnnouncementPush(
                ORG_ID, organizationSlug, List.of(1L), 77L, SURVEY_ID, "題名", false, 3L));
        ArgumentCaptor<NotificationOutboxPayload> payload = ArgumentCaptor.forClass(NotificationOutboxPayload.class);
        verify(payloadCodec).encode(payload.capture());
        return payload.getValue().fanout().actionUrl();
    }

    @Test
    @DisplayName("組織の slug が遷移先の scopeSlug に入る（内部 ID ではない）")
    void slugが入る() {
        assertThat(actionUrlOf("s-c6151c64"))
                .isEqualTo("/surveys/9?scope=ORGANIZATION&scopeSlug=s-c6151c64");
    }

    @Test
    @DisplayName("slug を解決できない場合、内部 ID を scopeSlug に入れず、スコープ無しの遷移先にする")
    void slug不明なら内部IDを入れない() {
        String url = actionUrlOf(null);

        assertThat(url).doesNotContain("scopeSlug=4");
        assertThat(url).isEqualTo("/surveys/9");
    }
}
