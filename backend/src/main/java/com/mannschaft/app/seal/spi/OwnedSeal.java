package com.mannschaft.app.seal.spi;

/**
 * 本人が持つ有効な（論理削除されていない）電子印鑑の要約（先行リリース 陣 A4-5 T9。CMP-261201-2347）。
 *
 * <p>他ドメイン（回覧板の押印）が「押印に使う印鑑が押印者本人のものか」を確かめるために返す。
 * 印影（SVG）は含めない。{@code variant} は印鑑の DB 上のバリアント名（{@code SealVariant#name()}）で、
 * 押印記録にはクライアントが送った値ではなくこの値を残す。</p>
 *
 * @param sealId      印鑑 ID
 * @param ownerUserId 印鑑の所有者
 * @param variant     印鑑のバリアント名（{@code LAST_NAME} / {@code FULL_NAME} / {@code FIRST_NAME}）
 */
public record OwnedSeal(Long sealId, Long ownerUserId, String variant) {
}
