package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.dto.RecipientResponse;
import com.mannschaft.app.circulation.dto.StampRequest;
import com.mannschaft.app.seal.spi.OwnedSeal;
import com.mannschaft.app.seal.spi.OwnedSealLookup;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 回覧板の押印の入口（先行リリース 陣 A4-5 T9。CMP-261201-2347）。
 *
 * <p>押印に使う印鑑を、押印者本人（＝受信者行の所有者。代理確認でも受信者本人）の有効な印鑑として
 * 印鑑ドメインの SPI（{@link OwnedSealLookup}）で照会し、その結果を {@link CirculationStampService#stamp} へ渡す。</p>
 *
 * <p><b>トランザクションを持たない理由</b>: 照会は印鑑ドメインの読み取り専用トランザクションで済ませ、回覧板の
 * 書き込みトランザクション（{@code CirculationStampService}）から印鑑ドメインの Repository へ届かせない
 * （番人 D-3T）。拒否するかどうかの判定は、既存の文書・受信者 ACL を通した後に押印サービスが行う
 * （照合結果で文書や受信者の存在を漏らさないため）。</p>
 */
@Service
@RequiredArgsConstructor
public class CirculationStampFacade {

    private final OwnedSealLookup ownedSealLookup;
    private final CirculationStampService stampService;

    /**
     * 押印する。
     *
     * @param documentId 文書ID
     * @param userId     押印者（認証主体）
     * @param request    押印リクエスト
     * @return 受信者レスポンス
     */
    public RecipientResponse stamp(Long documentId, Long userId, StampRequest request) {
        Optional<OwnedSeal> ownedSeal = ownedSealLookup.findOwnedSeal(request.getSealId(), userId);
        return stampService.stamp(documentId, userId, request, ownedSeal);
    }
}
