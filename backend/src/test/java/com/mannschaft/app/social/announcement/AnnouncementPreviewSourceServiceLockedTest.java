package com.mannschaft.app.social.announcement;

import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.ContentGateAccessService;
import com.mannschaft.app.social.announcement.dto.AnnouncementPreviewResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link AnnouncementPreviewSourceService#locked} の事前条件（CMP-261205-0005）。
 *
 * <p>titleHidden のゲートは呼び出し元が 404 に畳む決まりで、ここへ来たら呼び出し元の不具合。項目名・金額を載せずに
 * {@link IllegalStateException} で止め、ロック表示の合成（{@link ContentGateAccessService#describeLock}）を呼ばないことを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementPreviewSourceService#locked の titleHidden 事前条件")
class AnnouncementPreviewSourceServiceLockedTest {

    @Mock private ContentGateAccessService contentGateAccessService;
    @InjectMocks private AnnouncementPreviewSourceService service;

    private static final GateCheckResponse HIDDEN = new GateCheckResponse(false, true,
            List.of(new GateCheckResponse.RequiredItem(7L, "隠す項目", null, false)));
    private static final GateCheckResponse TITLE_ONLY = new GateCheckResponse(false, false,
            List.of(new GateCheckResponse.RequiredItem(8L, "見せる項目", null, false)));

    private static AnnouncementFeedEntity feed() {
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder()
                .scopeType(AnnouncementScopeType.TEAM).scopeId(10L)
                .sourceType(AnnouncementSourceType.BLOG_POST).sourceId(20L).authorId(1L).build();
        ReflectionTestUtils.setField(feed, "id", 30L);
        return feed;
    }

    @Test
    @DisplayName("お知らせ側のゲートが titleHidden なら IllegalStateException。項目は合成しない")
    void お知らせ側のtitleHiddenは事前条件違反() {
        assertThatThrownBy(() -> service.locked(feed(), 5L, HIDDEN, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("隠す項目");
        verifyNoInteractions(contentGateAccessService);
    }

    @Test
    @DisplayName("元ブログ側のゲートが titleHidden なら IllegalStateException（もう一方がロック表示可でも合成しない）")
    void 元ブログ側のtitleHiddenは事前条件違反() {
        assertThatThrownBy(() -> service.locked(feed(), 5L, TITLE_ONLY, HIDDEN))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("隠す項目");
        verifyNoInteractions(contentGateAccessService);
    }

    @Test
    @DisplayName("titleHidden でなければ describeLock の結果を paywall に載せる（陽性対照）")
    void titleHiddenでなければロック表示を返す() {
        GateCheckResponse described = new GateCheckResponse(false, false,
                List.of(new GateCheckResponse.RequiredItem(8L, "見せる項目", null, false)));
        when(contentGateAccessService.describeLock(eq(5L), any(), anyList())).thenReturn(described);
        AnnouncementPreviewResponse response = service.locked(feed(), 5L, TITLE_ONLY, null);
        assertThat(response.accessState()).isEqualTo("LOCKED");
        assertThat(response.paywall()).isSameAs(described);
    }
}
