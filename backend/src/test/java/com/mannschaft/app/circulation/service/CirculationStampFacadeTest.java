package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.dto.RecipientResponse;
import com.mannschaft.app.circulation.dto.StampRequest;
import com.mannschaft.app.seal.spi.OwnedSeal;
import com.mannschaft.app.seal.spi.OwnedSealLookup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * {@link CirculationStampFacade} の単体テスト（先行リリース 陣 A4-5 T9。CMP-261201-2347）。
 *
 * <p>押印の入口は、印鑑を押印者本人（＝受信者行の所有者）の印鑑として照会し、その結果を押印サービスへ渡す。
 * 照会は回覧板の書き込みトランザクションの外で行う（D-3T）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CirculationStampFacade 単体テスト（A4-5 T9）")
class CirculationStampFacadeTest {

    @Mock
    private OwnedSealLookup ownedSealLookup;

    @Mock
    private CirculationStampService stampService;

    @InjectMocks
    private CirculationStampFacade facade;

    @Test
    @DisplayName("印鑑は操作者本人の印鑑として照会し、結果をそのまま押印サービスへ渡す")
    void 操作者本人の印鑑として照会して渡す() {
        StampRequest request = new StampRequest(50L, "LAST_NAME", null, null);
        Optional<OwnedSeal> owned = Optional.of(new OwnedSeal(50L, 10L, "FULL_NAME"));
        RecipientResponse response = new RecipientResponse(1L, 100L, 10L, 0,
                "STAMPED", null, 50L, "FULL_NAME", (short) 0, false, null, null);
        given(ownedSealLookup.findOwnedSeal(50L, 10L)).willReturn(owned);
        given(stampService.stamp(100L, 10L, request, owned)).willReturn(response);

        assertThat(facade.stamp(100L, 10L, request)).isSameAs(response);
        verify(ownedSealLookup).findOwnedSeal(50L, 10L);
    }

    @Test
    @DisplayName("本人の印鑑でなければ空のまま渡し、拒否の判定（ACL の後）は押印サービスに任せる")
    void 照会が空なら空を渡す() {
        StampRequest request = new StampRequest(77L, null, null, null);
        given(ownedSealLookup.findOwnedSeal(77L, 10L)).willReturn(Optional.empty());

        facade.stamp(100L, 10L, request);

        verify(stampService).stamp(100L, 10L, request, Optional.empty());
    }
}
