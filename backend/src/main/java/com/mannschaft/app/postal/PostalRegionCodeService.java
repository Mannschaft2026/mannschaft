package com.mannschaft.app.postal;

import com.mannschaft.app.postal.entity.PostalCodeRegionEntity;
import com.mannschaft.app.postal.repository.PostalCodeRegionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 郵便番号 → 都道府県・市区町村コード（JIS X 0401 / X 0402）の変換窓口（CMP-261216-1824）。
 *
 * <p>マスタは {@code postal_code_regions}（日本郵便 KEN_ALL）。auth（利用者の地域書き込み・バックフィル）と
 * advertising（REGION_CITY の政令市コード展開）から呼ばれるため、中立な postal パッケージに置く。
 * Entity は返さず record を返す（ServiceApiEntityBoundaryArchTest）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PostalRegionCodeService {

    /** ハイフン類（全角・ダッシュ・長音記号を含む）と空白（全角を含む）。 */
    private static final Pattern SEPARATORS =
            Pattern.compile("[\\s\\u00A0\\u3000\\-\\u2010-\\u2015\\u2212\\uFE63\\uFF0D\\u30FC\\uFF70]");
    private static final Pattern SEVEN_DIGITS = Pattern.compile("^[0-9]{7}$");
    private static final int IN_CLAUSE_SIZE = 1_000;

    private final PostalCodeRegionRepository postalCodeRegionRepository;

    /**
     * JP の郵便番号をまとめて変換する（バックフィル用。郵便番号の件数に比例する問い合わせを出さない）。
     *
     * @param postalCodes 郵便番号（ハイフン有無を問わない）
     * @return 正規化済み7桁郵便番号 → 地域コード（マスタ未収録の番号は含めないか none）
     */
    public Map<String, RegionCodes> resolveJapanesePostalCodes(Collection<String> postalCodes) {
        List<String> normalized = postalCodes.stream()
                .map(PostalRegionCodeService::normalizeJapanese)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<String, List<PostalCodeRegionEntity>> rows = new HashMap<>();
        for (int from = 0; from < normalized.size(); from += IN_CLAUSE_SIZE) {
            List<String> part = normalized.subList(from, Math.min(from + IN_CLAUSE_SIZE, normalized.size()));
            for (PostalCodeRegionEntity row : postalCodeRegionRepository.findByPostalCodeIn(part)) {
                rows.computeIfAbsent(row.getPostalCode(), k -> new ArrayList<>()).add(row);
            }
        }
        Map<String, RegionCodes> result = new HashMap<>();
        rows.forEach((postalCode, matched) -> result.put(postalCode, collapse(matched)));
        return result;
    }

    /**
     * REGION_CITY の指定コードを、政令指定都市の市コード（例 横浜市 14100）ならその区コード（14101〜）へ展開する。
     * 区コード・一般市町村コードはそのまま残す。
     *
     * @param cityCodes 指定された市区町村コード（5桁）
     * @return 展開後のコード（入力を含む）
     */
    public List<String> expandDesignatedCityCodes(Collection<String> cityCodes) {
        Set<String> expanded = new LinkedHashSet<>();
        for (String cityCode : cityCodes) {
            expanded.add(cityCode);
            expanded.addAll(DesignatedCityWards.WARDS.getOrDefault(cityCode, List.of()));
        }
        return List.copyOf(expanded);
    }

    /**
     * JP の郵便番号を7桁へ正規化する。ハイフン類と空白を除いてちょうど ASCII 数字7桁のときだけ使う。
     *
     * @param postalCode 郵便番号（null/blank 可）
     * @return ハイフンなし7桁。郵便番号として扱えなければ null
     */
    public static String normalizeJapanese(String postalCode) {
        if (postalCode == null || postalCode.isBlank()) {
            return null;
        }
        // 0 埋めはしない（6桁などを埋めると別の実在番号に当たる）。ハイフン類と空白だけを除く。
        String normalized = SEPARATORS.matcher(postalCode).replaceAll("");
        return SEVEN_DIGITS.matcher(normalized).matches() ? normalized : null;
    }

    /** 該当行を規則（{@link RegionCodes}）に従って1つの地域コードへまとめる。 */
    private static RegionCodes collapse(List<PostalCodeRegionEntity> rows) {
        List<String> prefectures = rows.stream().map(PostalCodeRegionEntity::getPrefectureCode).distinct().toList();
        if (prefectures.size() != 1) {
            return RegionCodes.none();
        }
        List<String> cities = rows.stream().map(PostalCodeRegionEntity::getCityCode).distinct().toList();
        return new RegionCodes(prefectures.get(0), cities.size() == 1 ? cities.get(0) : null);
    }
}
