package com.mannschaft.app.family.service;

import com.mannschaft.app.chat.service.ChatMessageFacade;
import com.mannschaft.app.chat.service.ChatShareTargetQueryService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.family.FamilyErrorCode;
import com.mannschaft.app.family.dto.CoinTossResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 段取りの失敗時の約束だけを見る。文面・認可・実 DB の競合は FamilyLifeUtilityRepairContractIT が見る。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CoinTossShareFacade 単体テスト（失敗時の段取り）")
class CoinTossShareFacadeTest {

    @Mock private CoinTossService coinTossService;
    @Mock private CoinTossShareWriter coinTossShareWriter;
    @Mock private ChatShareTargetQueryService chatShareTargetQueryService;
    @Mock private ChatMessageFacade chatMessageFacade;
    @Mock private NameResolverService nameResolverService;
    @InjectMocks private CoinTossShareFacade facade;

    @BeforeEach
    void 共有できる結果と共有先() {
        given(coinTossService.getShareable(1L, 10L, 100L)).willReturn(new CoinTossResponse(
                10L, "COIN", null, List.of("表", "裏"), 0, "表", false, LocalDateTime.of(2026, 12, 24, 9, 0)));
        given(chatShareTargetQueryService.canShareToTeamChannel(1L, 5L, 100L)).willReturn(true);
        given(nameResolverService.resolveUserDisplayName(100L)).willReturn("投げる人");
    }

    @Test
    @DisplayName("AC-8: 投稿に失敗したら印を戻し、元の例外をそのまま投げる")
    void 投稿失敗で印を戻す() {
        RuntimeException sendFailure = new IllegalStateException("送信失敗");
        given(coinTossShareWriter.claim(10L)).willReturn(true);
        given(chatMessageFacade.sendMessage(eq(5L), any(), eq(100L))).willThrow(sendFailure);

        assertThatThrownBy(() -> facade.share(1L, 10L, 100L, 5L)).isSameAs(sendFailure).hasNoSuppressedExceptions();
        verify(coinTossShareWriter).release(10L);
    }

    @Test
    @DisplayName("AC-8: 印を戻すのにも失敗したら、元の例外に添えて投げる")
    void 印の戻しの失敗は元の例外に添える() {
        RuntimeException sendFailure = new IllegalStateException("送信失敗");
        RuntimeException releaseFailure = new IllegalStateException("戻し失敗");
        given(coinTossShareWriter.claim(10L)).willReturn(true);
        given(chatMessageFacade.sendMessage(eq(5L), any(), eq(100L))).willThrow(sendFailure);
        willThrow(releaseFailure).given(coinTossShareWriter).release(10L);

        Throwable thrown = catchThrowable(() -> facade.share(1L, 10L, 100L, 5L));

        assertThat(thrown).isSameAs(sendFailure);
        assertThat(thrown.getSuppressed()).containsExactly(releaseFailure);
    }

    @Test
    @DisplayName("AC-6: 検査の後に他の要求が先に共有していたら、投稿せず FAMILY_009。相手の印は戻さない")
    void 競合に負けたら投稿しない() {
        given(coinTossShareWriter.claim(10L)).willReturn(false);

        assertThatThrownBy(() -> facade.share(1L, 10L, 100L, 5L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FamilyErrorCode.FAMILY_009));
        verify(chatMessageFacade, never()).sendMessage(any(), any(), any());
        verify(coinTossShareWriter, never()).release(any());
    }
}
