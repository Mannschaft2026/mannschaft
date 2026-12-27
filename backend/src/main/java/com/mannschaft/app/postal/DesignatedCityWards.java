package com.mannschaft.app.postal;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * 政令指定都市（20市）の市コード → 行政区コードの対応表（CMP-261216-1824）。
 *
 * <p>出典: 総務省「全国地方公共団体コード」（JIS X 0401 / X 0402。ここでは検査数字を除く 5 桁）。
 * 浜松市は 2024-01-01 の区再編後のコード（中央区 22138・浜名区 22139・天竜区 22140）。
 * 郵便番号マスタ（postal_code_regions）は市名を持たず、区コードの連番も市ごとに欠番があるため、
 * コードの規則性から推測せず表で持つ。政令指定都市の指定・区の再編があったら本表を更新する。</p>
 */
final class DesignatedCityWards {

    /** 市コード → 区コード。 */
    static final Map<String, List<String>> WARDS = Map.ofEntries(
            Map.entry("01100", range(1101, 1110)),  // 札幌市
            Map.entry("04100", range(4101, 4105)),  // 仙台市
            Map.entry("11100", range(11101, 11110)), // さいたま市
            Map.entry("12100", range(12101, 12106)), // 千葉市
            Map.entry("14100", range(14101, 14118)), // 横浜市
            Map.entry("14130", range(14131, 14137)), // 川崎市
            Map.entry("14150", range(14151, 14153)), // 相模原市
            Map.entry("15100", range(15101, 15108)), // 新潟市
            Map.entry("22100", range(22101, 22103)), // 静岡市
            Map.entry("22130", range(22138, 22140)), // 浜松市
            Map.entry("23100", range(23101, 23116)), // 名古屋市
            Map.entry("26100", range(26101, 26111)), // 京都市
            Map.entry("27100", codes(27102, 27103, 27104, 27106, 27107, 27108, 27109, 27111, // 大阪市（欠番あり）
                    27113, 27114, 27115, 27116, 27117, 27118, 27119, 27120, 27121, 27122,
                    27123, 27124, 27125, 27126, 27127, 27128)),
            Map.entry("27140", range(27141, 27147)), // 堺市
            Map.entry("28100", codes(28101, 28102, 28105, 28106, 28107, 28108, 28109, 28110, 28111)), // 神戸市
            Map.entry("33100", range(33101, 33104)), // 岡山市
            Map.entry("34100", range(34101, 34108)), // 広島市
            Map.entry("40100", codes(40101, 40103, 40105, 40106, 40107, 40108, 40109)), // 北九州市
            Map.entry("40130", range(40131, 40137)), // 福岡市
            Map.entry("43100", range(43101, 43105))); // 熊本市

    private DesignatedCityWards() {
    }

    private static List<String> range(int from, int to) {
        return IntStream.rangeClosed(from, to).mapToObj(DesignatedCityWards::format).toList();
    }

    private static List<String> codes(int... values) {
        return IntStream.of(values).mapToObj(DesignatedCityWards::format).toList();
    }

    private static String format(int code) {
        return String.format("%05d", code);
    }
}
