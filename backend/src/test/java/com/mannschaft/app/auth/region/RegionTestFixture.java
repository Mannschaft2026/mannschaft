package com.mannschaft.app.auth.region;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.EncryptionService;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * CMP-261216-1824 試練用: 郵便番号マスタ（postal_code_regions）と、郵便番号・地域4列を持つ利用者を
 * 実 MySQL へ投入するフィクスチャ。地域の書き込みは AFTER_COMMIT のリスナーで起きるため、
 * 投入はコミットされる。{@link #cleanUp()} で必ず後始末する。
 *
 * <p>実在の郵便番号と JIS コードの対応（日本郵便 KEN_ALL・総務省 全国地方公共団体コード）:</p>
 * <ul>
 *   <li>100-0001 東京都千代田区千代田 → 13 / 13101</li>
 *   <li>160-0022 東京都新宿区新宿 → 13 / 13104</li>
 *   <li>230-0051 神奈川県横浜市鶴見区鶴見中央 → 14 / 14101（政令市の区）</li>
 *   <li>231-0023 神奈川県横浜市中区山下町 → 14 / 14104（政令市の区）</li>
 * </ul>
 * <p>架空（000- は日本郵便で使われない）: 000-0011 は同一県内の2市区町村（13101・13102）、
 * 000-0012 は県をまたぐ2市区町村（13101・14101）にまたがる番号として置く。000-0099 はマスタに置かない。</p>
 */
public final class RegionTestFixture {

    public static final String CHIYODA_POSTAL = "1000001";
    public static final String SHINJUKU_POSTAL = "1600022";
    public static final String TSURUMI_POSTAL = "2300051";
    public static final String YOKOHAMA_NAKA_POSTAL = "2310023";
    public static final String SAME_PREF_STRADDLING_POSTAL = "0000011";
    public static final String CROSS_PREF_STRADDLING_POSTAL = "0000012";
    public static final String UNLISTED_POSTAL = "0000099";

    private final JdbcTemplate jdbc;
    private final UserRepository userRepository;
    private final EncryptionService encryptionService;
    private final List<Long> created = Collections.synchronizedList(new ArrayList<>());

    public RegionTestFixture(JdbcTemplate jdbc, UserRepository userRepository, EncryptionService encryptionService) {
        this.jdbc = jdbc;
        this.userRepository = userRepository;
        this.encryptionService = encryptionService;
    }

    /** 試練で使うマスタ行を入れる（冪等）。 */
    public void seedMaster() {
        String[][] rows = {
                {CHIYODA_POSTAL, "13", "13101"},
                {SHINJUKU_POSTAL, "13", "13104"},
                {TSURUMI_POSTAL, "14", "14101"},
                {YOKOHAMA_NAKA_POSTAL, "14", "14104"},
                {SAME_PREF_STRADDLING_POSTAL, "13", "13101"},
                {SAME_PREF_STRADDLING_POSTAL, "13", "13102"},
                {CROSS_PREF_STRADDLING_POSTAL, "13", "13101"},
                {CROSS_PREF_STRADDLING_POSTAL, "14", "14101"},
        };
        for (String[] r : rows) {
            jdbc.update("INSERT IGNORE INTO postal_code_regions (postal_code, prefecture_code, city_code) VALUES (?, ?, ?)",
                    r[0], r[1], r[2]);
        }
        jdbc.update("DELETE FROM postal_code_regions WHERE postal_code = ?", UNLISTED_POSTAL);
    }

    /** 利用者を作る。地域4列は pref/city から hash まで既存の流儀（EncryptionService#hmac）で埋める。 */
    public UserEntity user(String countryCode, String locale, String postalCode, String pref, String city) {
        return user(countryCode, locale, postalCode, pref, city, null);
    }

    /** 生年月日つき（広告の年齢判定に通る利用者）。 */
    public UserEntity user(String countryCode, String locale, String postalCode, String pref, String city,
                           LocalDate birthDate) {
        UserEntity user = UserEntity.builder()
                .email("cmp1824-" + UUID.randomUUID() + "@example.com")
                .passwordHash("{noop}unused")
                .lastName("試練").firstName("地域").displayName("地域試練")
                .status(UserEntity.UserStatus.ACTIVE)
                .isSearchable(false)
                .locale(locale)
                .timezone("Asia/Tokyo")
                .countryCode(countryCode)
                .postalCode(postalCode)
                .prefectureCode(pref)
                .prefectureCodeHash(pref == null ? null : encryptionService.hmac(pref))
                .cityCode(city)
                .cityCodeHash(city == null ? null : encryptionService.hmac(city))
                .birthDate(birthDate == null ? null : birthDate.toString())
                .birthYear(birthDate == null ? null : birthDate.getYear())
                .build();
        UserEntity saved = userRepository.saveAndFlush(user);
        created.add(saved.getId());
        return saved;
    }

    /** 他経路（登録など）で作られた利用者を後始末の対象に加える。 */
    public void track(Long userId) {
        created.add(userId);
    }

    /** DB から再読込した地域4列（コードは復号済み）。 */
    public Region region(Long userId) {
        UserEntity u = userRepository.findById(userId).orElseThrow();
        return new Region(u.getPrefectureCode(), u.getPrefectureCodeHash(), u.getCityCode(), u.getCityCodeHash());
    }

    /** 期待する地域4列（hash は EncryptionService#hmac）。 */
    public Region expected(String pref, String city) {
        return new Region(pref, pref == null ? null : encryptionService.hmac(pref),
                city, city == null ? null : encryptionService.hmac(city));
    }

    /** 投入した利用者と、その利用者に紐づく試練中の付随行を消す。 */
    public void cleanUp() {
        for (Long id : List.copyOf(created)) {
            jdbc.update("DELETE FROM email_verification_tokens WHERE user_id = ?", id);
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ? OR target_user_id = ?", id, id);
            jdbc.update("DELETE FROM notifications WHERE user_id = ? OR actor_id = ?", id, id);
            jdbc.update("DELETE FROM user_weather_locations WHERE user_id = ?", id);
            jdbc.update("DELETE FROM user_ad_preferences WHERE user_id = ?", id);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        created.clear();
    }

    /** 地域4列。 */
    public record Region(String prefectureCode, String prefectureCodeHash, String cityCode, String cityCodeHash) {
        public static final Region NONE = new Region(null, null, null, null);
    }
}
