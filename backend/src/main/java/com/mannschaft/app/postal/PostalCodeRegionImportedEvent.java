package com.mannschaft.app.postal;

/**
 * 郵便番号→地方公共団体コードのマスタ（postal_code_regions）の取り込みがコミットされたことを通知する
 * （CMP-261216-1824）。auth が受けて利用者の地域コードを再計算する。
 *
 * <p>postal はモジュール境界の違反ゼロが必須のため、common の非公開型（BaseEvent 等）を継承せず、
 * 他モジュールが受けられるよう公開パッケージ直下に置く。</p>
 */
public record PostalCodeRegionImportedEvent() {
}
