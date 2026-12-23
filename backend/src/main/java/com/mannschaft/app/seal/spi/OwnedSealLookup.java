package com.mannschaft.app.seal.spi;

import java.util.Optional;

/**
 * 印鑑の所有者照合（先行リリース 陣 A4-5 T9。CMP-261201-2347）。
 *
 * <h2>なぜ要るか</h2>
 * <p>回覧板の押印（{@code CirculationStampService#stamp}）は、受け取った {@code sealId} が誰の印鑑かを
 * 見ていなかったため、他人の印鑑 ID で押印記録を作れた。マスター裁可（2026-12-17 Q1）で回覧板の押印が
 * 閉鎖中にも到達するようになったため、押印される受信者行の所有者の印鑑だけを受け付ける。</p>
 *
 * <p>回覧板ドメインから印鑑ドメインの Repository を直接引かないための境界（前例: {@code payment/spi}）。
 * 照会は印鑑ドメインの読み取り専用トランザクションで行い、回覧板の書き込みトランザクションの外で呼ぶ
 * （D-3T: 書き込みの整合性を他ドメインの Repository へ広げない）。</p>
 */
public interface OwnedSealLookup {

    /**
     * 指定の利用者が持つ有効な印鑑を返す。
     *
     * <p>不在・他人の印鑑・論理削除済みは、いずれも空を返す（呼び出し側は区別せず同じ応答で拒否する。
     * 存在のオラクルを作らないため）。</p>
     *
     * @param sealId      印鑑 ID（null は空）
     * @param ownerUserId 所有者であるべき利用者（null は空）
     * @return 本人の有効な印鑑。該当しなければ空
     */
    Optional<OwnedSeal> findOwnedSeal(Long sealId, Long ownerUserId);
}
