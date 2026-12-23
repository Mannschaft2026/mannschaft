package com.mannschaft.app.postal;

/**
 * 郵便番号から割り出した地方公共団体コード（CMP-261216-1824）。
 *
 * <p>どちらも null 可。規則（{@link PostalRegionCodeService#resolve}）:</p>
 * <ul>
 *   <li>実効国が JP 以外・郵便番号なし・マスタ未収録 → 両方 null</li>
 *   <li>同じ郵便番号が同一県内の複数市区町村にまたがる → 県のみ（cityCode は null）</li>
 *   <li>県もまたがる → 両方 null</li>
 * </ul>
 *
 * @param prefectureCode JIS X 0401 都道府県コード（2桁）。null 可
 * @param cityCode       JIS X 0402 市区町村コード（5桁。政令市は区のコード）。null 可
 */
public record RegionCodes(String prefectureCode, String cityCode) {

    private static final RegionCodes NONE = new RegionCodes(null, null);

    /** 両方 null（地域を割り出せない）。 */
    public static RegionCodes none() {
        return NONE;
    }
}
