package com.mannschaft.app.advertising.agegate;

import com.mannschaft.app.advertising.service.AdAgeEligibilityService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1823 広告の年齢判定窓口 {@link AdAgeEligibilityService} の受け入れテスト（試練 / red 先行）。
 *
 * <p>実 Bean・実 MySQL（{@link AbstractMySqlIntegrationTest} の MOCK 設定）で検査する。時刻は窓口の
 * {@code *At(..., Instant)} に固定の {@link Instant} を渡し（TEST_CONVENTION §2.4 の 3「固定入力」）、
 * 生年月日もその固定時刻に対して組むので、実時刻に依存しない。</p>
 *
 * <p>試験データは {@code @Transactional} で自動 rollback する（通知の観測は無い）。</p>
 */
@Transactional
@DisplayName("CMP-261216-1823 広告の年齢判定窓口（試練）")
class AdAgeEligibilityServiceIT extends AbstractMySqlIntegrationTest {

    /** 固定の判定時刻（2026-12-22 12:00 JST）。 */
    private static final Instant FIXED_NOW = Instant.parse("2026-12-22T03:00:00Z");
    private static final LocalDate ADULT_BIRTH = LocalDate.of(1990, 1, 1);
    private static final LocalDate MINOR17_BIRTH = LocalDate.of(2009, 6, 1);

    @Autowired private AdAgeEligibilityService eligibility;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EncryptionService encryptionService;

    private AdAgeTestUsers users;

    @BeforeEach
    void setUp() {
        users = new AdAgeTestUsers(jdbc, encryptionService);
    }

    @Test
    @DisplayName("AC-4: 今年18歳になる人は、利用者TZ（Asia/Tokyo）の暦日で誕生日前日は外れ、当日0時から入る")
    void ac4_境界_東京の暦日で誕生日前日は外れ当日は入る() {
        Long user = users.withBirthDate(LocalDate.of(2008, 12, 23), "Asia/Tokyo", null);
        Instant dayBeforeLastSecond = Instant.parse("2026-12-22T14:59:59Z"); // JST 12/22 23:59:59
        Instant birthdayMidnight = Instant.parse("2026-12-22T15:00:00Z");    // JST 12/23 00:00:00

        assertThat(eligibility.isEligibleAt(user, dayBeforeLastSecond)).as("誕生日前日（JST）は未成年").isFalse();
        assertThat(eligibility.filterEligibleAt(List.of(user), dayBeforeLastSecond)).as("誕生日前日は外れる").isEmpty();
        assertThat(eligibility.isEligibleAt(user, birthdayMidnight)).as("誕生日当日（JST）は18歳").isTrue();
        assertThat(eligibility.filterEligibleAt(List.of(user), birthdayMidnight)).containsExactly(user);
    }

    @Test
    @DisplayName("AC-4: 暦日は利用者本人のTZで決める（America/Los_Angeles の人は東京で誕生日でも現地前日なら外れる）")
    void ac4_境界_利用者TZの暦日で判定する() {
        Long la = users.withBirthDate(LocalDate.of(2008, 12, 23), "America/Los_Angeles", null);
        Instant laDayBefore = Instant.parse("2026-12-23T07:59:59Z"); // LA 12/22 23:59:59（JST では 12/23 16:59）
        Instant laBirthday = Instant.parse("2026-12-23T08:00:00Z");  // LA 12/23 00:00:00

        assertThat(eligibility.isEligibleAt(la, laDayBefore)).as("現地前日は未成年（JST 基準で判定してはならない）").isFalse();
        assertThat(eligibility.isEligibleAt(la, laBirthday)).as("現地の誕生日当日は18歳").isTrue();
    }

    @Test
    @DisplayName("AC-9: 18歳到達の翌日以降は対象に戻る（前日に外れていた同じ人が翌日は入る）")
    void ac9_18歳到達の翌日には対象に戻る() {
        Long user = users.withBirthDate(LocalDate.of(2008, 12, 23), "Asia/Tokyo", null);
        Instant dayBefore = Instant.parse("2026-12-22T03:00:00Z"); // JST 12/22 12:00
        Instant dayAfter = Instant.parse("2026-12-24T03:00:00Z");  // JST 12/24 12:00

        assertThat(eligibility.filterEligibleAt(List.of(user), dayBefore)).as("到達前は外れる").isEmpty();
        assertThat(eligibility.filterEligibleAt(List.of(user), dayAfter)).as("到達翌日は戻る").containsExactly(user);
        assertThat(eligibility.isEligibleAt(user, dayAfter)).isTrue();
    }

    @Test
    @DisplayName("AC-5: 年齢不明（birth_year NULL／birth_dateなし／birth_date解析不能）は成人の生年でも窓口で外れる")
    void ac5_年齢不明は窓口で外れる() {
        Long adult = users.withBirthDate(ADULT_BIRTH, "Asia/Tokyo", null);
        Long noInfo = users.withoutBirthInfo(null);
        Long yearOnly = users.withBirthYearOnly(1990, null);
        Long unparsable = users.withUnparsableBirthDate(1990, null);

        assertThat(eligibility.filterEligibleAt(List.of(adult, noInfo, yearOnly, unparsable), FIXED_NOW))
                .as("成人と確定した者だけが残る（fail-closed）")
                .containsExactly(adult);
        assertThat(eligibility.isEligibleAt(noInfo, FIXED_NOW)).as("birth_year NULL").isFalse();
        assertThat(eligibility.isEligibleAt(yearOnly, FIXED_NOW)).as("birth_date NULL").isFalse();
        assertThat(eligibility.isEligibleAt(unparsable, FIXED_NOW)).as("birth_date 解析不能").isFalse();
    }

    @Test
    @DisplayName("AC-5: 存在しない利用者IDは年齢を確定できないので外れる")
    void ac5_存在しない利用者は外れる() {
        Long missing = 9_876_543_210L;
        assertThat(eligibility.isEligibleAt(missing, FIXED_NOW)).isFalse();
        assertThat(eligibility.filterEligibleAt(List.of(missing), FIXED_NOW)).isEmpty();
    }

    @Test
    @DisplayName("AC-10: 全員が未成年・年齢不明の入力は空を返し、0件・null の入力も例外にならず空を返す")
    void ac10_全員除外と0件入力は空() {
        Long minor = users.withBirthDate(MINOR17_BIRTH, "Asia/Tokyo", null);
        Long noInfo = users.withoutBirthInfo(null);

        assertThat(eligibility.filterEligibleAt(List.of(minor, noInfo), FIXED_NOW)).as("全員除外は空").isEmpty();
        assertThat(eligibility.filterEligibleAt(List.of(), FIXED_NOW)).isEmpty();
        assertThat(eligibility.filterEligibleAt(null, FIXED_NOW)).isEmpty();
        assertThat(eligibility.filterEligible(List.of())).isEmpty();
    }

    @Test
    @DisplayName("AC-11: 50人と500人で窓口のクエリ数がNに比例しない（chunk取得。N+1にしない）")
    void ac11_クエリ数が対象者数に比例しない() {
        Population fifty = seed(50);
        Population fiveHundred = seed(500);

        Measured m50 = measure(fifty.all());
        Measured m500 = measure(fiveHundred.all());

        assertThat(m50.eligible()).as("N=50: 成人だけが残る").containsExactlyInAnyOrderElementsOf(fifty.adults());
        assertThat(m500.eligible()).as("N=500: 成人だけが残る").containsExactlyInAnyOrderElementsOf(fiveHundred.adults());
        assertThat(m50.selects()).as("N=50: 年齢を DB から読んでいる").isPositive();
        assertThat(m50.selects()).as("N=50: 定数回（chunk ≥ 100 前提で 1 chunk ＋ 定数）").isLessThanOrEqualTo(3);
        assertThat(m500.selects())
                .as("N=500: N に比例しない（chunk ≥ 100 前提で N/100 ＋ 定数以下。1人1クエリなら 500 回）")
                .isLessThanOrEqualTo(7);
    }

    @Test
    @DisplayName("AC-13: 復号できない利用者だけが外れ、他は止まらない（窓口）")
    void ac13_復号できない利用者だけが外れ他は止まらない() {
        Long adultA = users.withBirthDate(ADULT_BIRTH, "Asia/Tokyo", null);
        Long corrupted = users.withCorruptedBirthDate(1990, null);
        Long adultB = users.withBirthDate(ADULT_BIRTH, "Asia/Tokyo", null);

        assertThat(eligibility.filterEligibleAt(List.of(adultA, corrupted, adultB), FIXED_NOW))
                .containsExactly(adultA, adultB);
        assertThat(eligibility.isEligibleAt(corrupted, FIXED_NOW)).as("復号できなければ年齢不明").isFalse();
    }

    // ------------------------------------------------------------------

    private record Population(List<Long> all, Set<Long> adults) {
    }

    private record Measured(Set<Long> eligible, long selects) {
    }

    /** 4人に1人を未成年・7人に1人を年齢不明にした母集団。 */
    private Population seed(int n) {
        List<Long> all = new ArrayList<>(n);
        Set<Long> adults = new HashSet<>();
        for (int i = 0; i < n; i++) {
            Long id;
            if (i % 4 == 1) {
                id = users.withBirthDate(MINOR17_BIRTH, "Asia/Tokyo", null);
            } else if (i % 7 == 3) {
                id = users.withBirthYearOnly(1990, null);
            } else {
                id = users.withBirthDate(ADULT_BIRTH, "Asia/Tokyo", null);
                adults.add(id);
            }
            all.add(id);
        }
        return new Population(all, adults);
    }

    private Measured measure(List<Long> ids) {
        Set<Long> eligible;
        List<String> statements;
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            eligible = eligibility.filterEligibleAt(ids, FIXED_NOW);
            statements = window.statements();
        }
        long selects = statements.stream()
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> s.startsWith("select") && s.contains(" from "))
                .count();
        return new Measured(eligible, selects);
    }
}
