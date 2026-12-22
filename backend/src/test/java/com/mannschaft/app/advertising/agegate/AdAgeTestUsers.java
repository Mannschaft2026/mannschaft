package com.mannschaft.app.advertising.agegate;

import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * CMP-261216-1823 試練用: 年齢情報（{@code birth_year} 平文・{@code birth_date} 暗号化）を持つ利用者を
 * 実 MySQL へ投入するフィクスチャ。
 *
 * <p>{@code birth_date} は {@code EncryptedStringConverter}（AES-256-GCM）と同じ {@link EncryptionService#encrypt}
 * で暗号化して入れる（自前で暗号化を再実装しない）。{@code city_code_hash} は REGION_CITY 評価器と同じ
 * {@link EncryptionService#hmac} で埋める。試験ごとに乱数の市区町村コードを使い、他の試験が残した利用者を
 * 拾わないようにする。</p>
 */
public final class AdAgeTestUsers {

    private final JdbcTemplate jdbc;
    private final EncryptionService encryptionService;
    private final List<Long> created = new ArrayList<>();

    public AdAgeTestUsers(JdbcTemplate jdbc, EncryptionService encryptionService) {
        this.jdbc = jdbc;
        this.encryptionService = encryptionService;
    }

    /** 他の試験と衝突しにくい5桁の市区町村コード（JIS X 0402 形式）を返す。 */
    public static String randomCityCode() {
        return Integer.toString(90_000 + (int) (Math.random() * 9_999));
    }

    /** 生年月日が確定している利用者（birth_year は生年月日の年）。 */
    public Long withBirthDate(LocalDate birthDate, String timezone, String cityCode) {
        return insert(birthDate.getYear(), encryptionService.encrypt(birthDate.toString()), timezone, cityCode);
    }

    /** 年齢不明: birth_year も birth_date も NULL。 */
    public Long withoutBirthInfo(String cityCode) {
        return insert(null, null, "Asia/Tokyo", cityCode);
    }

    /** 年齢不明: birth_year はあるが birth_date が NULL。 */
    public Long withBirthYearOnly(int birthYear, String cityCode) {
        return insert(birthYear, null, "Asia/Tokyo", cityCode);
    }

    /** 年齢不明: birth_year はあるが birth_date が解析できない文字列。 */
    public Long withUnparsableBirthDate(int birthYear, String cityCode) {
        return insert(birthYear, encryptionService.encrypt("not-a-date"), "Asia/Tokyo", cityCode);
    }

    /** 復号できない利用者: birth_year は成人だが、birth_date の暗号文が1文字壊れている。 */
    public Long withCorruptedBirthDate(int birthYear, String cityCode) {
        return insert(birthYear, corrupt(encryptionService.encrypt(birthYear + "-01-01")), "Asia/Tokyo", cityCode);
    }

    /** 正しい暗号文の途中の1文字を別の Base64 文字に差し替える（形は暗号文のまま、GCM 認証だけ失敗する）。 */
    public static String corrupt(String ciphertext) {
        char[] chars = ciphertext.toCharArray();
        chars[20] = chars[20] == 'A' ? 'B' : 'A';
        return new String(chars);
    }

    /** 投入した利用者 ID（後始末用）。 */
    public List<Long> created() {
        return List.copyOf(created);
    }

    /** 投入した利用者を消す（commit される試験用）。 */
    public void cleanUp() {
        for (Long id : created) {
            jdbc.update("DELETE FROM user_ad_preferences WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        created.clear();
    }

    /** 既存の利用者の生年情報だけを書き換える（他基底のフィクスチャで作った利用者用）。 */
    public static String encryptedBirthDate(EncryptionService encryptionService, LocalDate birthDate) {
        return encryptionService.encrypt(birthDate.toString());
    }

    private Long insert(Integer birthYear, String birthDateCiphertext, String timezone, String cityCode) {
        String email = "cmp1823-" + UUID.randomUUID() + "@example.test";
        var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, email);
        String cityHash = cityCode == null ? null : encryptionService.hmac(cityCode);
        jdbc.update("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                        + "is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, "
                        + "encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, "
                        + "care_notification_enabled, offline_only, birth_year, birth_date, city_code_hash, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, '年齢', '試験', '年齢試験', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', ?, 0, 'PUBLIC', 1, 0, ?, ?, ?, NOW(), NOW())",
                emailColumns.ciphertext(), emailColumns.lookup(), timezone, birthYear, birthDateCiphertext, cityHash);
        Long id = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
        created.add(id);
        return id;
    }
}
