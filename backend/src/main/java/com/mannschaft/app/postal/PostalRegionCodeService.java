package com.mannschaft.app.postal;

import com.mannschaft.app.postal.repository.PostalCodeRegionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 郵便番号 → 都道府県・市区町村コード（JIS X 0401 / X 0402）の変換窓口（CMP-261216-1824）。
 *
 * <p>マスタは {@code postal_code_regions}（日本郵便 KEN_ALL）。auth（利用者の地域書き込み・バックフィル）と
 * advertising（REGION_CITY の政令市コード展開）から呼ばれるため、中立な postal パッケージに置く。
 * Entity は返さず record を返す（ServiceApiEntityBoundaryArchTest）。</p>
 *
 * <p><b>試練骨格</b>: 本体は出陣で実装する。現状は常に「割り出せない」を返す。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PostalRegionCodeService {

    private final PostalCodeRegionRepository postalCodeRegionRepository;

    /**
     * 実効国と郵便番号から地域コードを割り出す。規則は {@link RegionCodes} を参照。
     *
     * @param effectiveCountryCode 実効国（{@link CountryResolver#resolve} の結果。null 可）
     * @param postalCode           利用者の郵便番号（ハイフン有無を問わない。null/blank 可）
     * @return 地域コード（割り出せなければ {@link RegionCodes#none()}）
     */
    public RegionCodes resolve(String effectiveCountryCode, String postalCode) {
        // 試練骨格: 出陣で実装する。
        return RegionCodes.none();
    }

    /**
     * JP の郵便番号をまとめて変換する（バックフィル用。郵便番号の件数に比例する問い合わせを出さない）。
     *
     * @param postalCodes 郵便番号（ハイフン有無を問わない）
     * @return 正規化済み7桁郵便番号 → 地域コード（マスタ未収録の番号は含めないか none）
     */
    public Map<String, RegionCodes> resolveJapanesePostalCodes(Collection<String> postalCodes) {
        // 試練骨格: 出陣で実装する。
        return Map.of();
    }

    /**
     * REGION_CITY の指定コードを、政令指定都市の市コード（例 横浜市 14100）ならその区コード（14101〜）へ展開する。
     * 区コード・一般市町村コードはそのまま残す。
     *
     * @param cityCodes 指定された市区町村コード（5桁）
     * @return 展開後のコード（入力を含む）
     */
    public List<String> expandDesignatedCityCodes(Collection<String> cityCodes) {
        // 試練骨格: 出陣で実装する（現状は展開しない）。
        return List.copyOf(cityCodes);
    }
}
