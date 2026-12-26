package com.mannschaft.app.auth.region;

import com.mannschaft.app.advertising.agegate.AdAgeTestUsers;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.UserRegionCodeBackfillBatchService;
import com.mannschaft.app.auth.service.UserRegionCodeTxService;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.postal.RegionCodes;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * CMP-261216-1824 地域4列のバックフィル（{@link UserRegionCodeBackfillBatchService}）の受け入れテスト（試練 / red 先行）。
 *
 * <p>郵便番号は AES-256-GCM（ランダム IV）の暗号化列なので、実 MySQL で暗号文を経由して検査する。
 * バックフィルはチャンクごとに独立コミットするため、クラス {@code @Transactional} を付けない
 * （{@code UserBirthYearBackfillBatchIntegrationTest} と同じ理由）。投入行は後始末で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1824 地域コードのバックフィル（試練）")
class UserRegionCodeBackfillIT extends AbstractMySqlIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository userRepository;
    @Autowired private EncryptionService encryptionService;
    @Autowired private UserRegionCodeBackfillBatchService backfill;
    @Autowired private UserRegionCodeTxService txService;

    private RegionTestFixture fx;

    @BeforeEach
    void setUp() {
        fx = new RegionTestFixture(jdbc, userRepository, encryptionService);
        fx.seedMaster();
    }

    @AfterEach
    void tearDown() {
        fx.cleanUp();
    }

    @Test
    @DisplayName("AC-9: 既存利用者（地域 NULL／古い値／JP 以外なのに値あり）へ一括反映される")
    void ac9_既存利用者へ一括反映される() {
        UserEntity empty = fx.user(null, "ja", "100-0001", null, null);
        UserEntity stale = fx.user("JP", "ja", RegionTestFixture.SHINJUKU_POSTAL, "13", "13101");
        UserEntity ward = fx.user(null, "ja", "230-0051", null, null);
        UserEntity foreign = fx.user("US", "en", RegionTestFixture.CHIYODA_POSTAL, "13", "13101");

        backfill.execute();

        assertThat(fx.region(empty.getId())).as("地域 NULL → 千代田区").isEqualTo(fx.expected("13", "13101"));
        assertThat(fx.region(stale.getId())).as("古い値 → 新宿区").isEqualTo(fx.expected("13", "13104"));
        assertThat(fx.region(ward.getId())).as("政令市は区のコード").isEqualTo(fx.expected("14", "14101"));
        assertThat(fx.region(foreign.getId())).as("実効国が JP 以外 → 4列 NULL").isEqualTo(RegionTestFixture.Region.NONE);
    }

    @Test
    @DisplayName("AC-9: 再実行しても結果が変わらない（冪等）")
    void ac9_再実行で結果が変わらない() {
        UserEntity a = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        UserEntity b = fx.user(null, "ja", RegionTestFixture.SAME_PREF_STRADDLING_POSTAL, null, null);

        backfill.execute();
        RegionTestFixture.Region firstA = fx.region(a.getId());
        RegionTestFixture.Region firstB = fx.region(b.getId());
        backfill.execute();

        assertThat(firstA).as("1回目で反映されている").isEqualTo(fx.expected("13", "13101"));
        assertThat(firstB).as("同一県内またがりは県のみ").isEqualTo(fx.expected("13", null));
        assertThat(fx.region(a.getId())).as("2回目も同じ").isEqualTo(firstA);
        assertThat(fx.region(b.getId())).as("2回目も同じ").isEqualTo(firstB);
    }

    @Test
    @DisplayName("AC-9: 途中の1件の郵便番号が復号できなくても、前後の利用者は反映され、バッチは例外で止まらない")
    void ac9_復号失敗の1件があっても他は進む() {
        UserEntity before = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        UserEntity broken = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        UserEntity after = fx.user(null, "ja", RegionTestFixture.SHINJUKU_POSTAL, null, null);
        jdbc.update("UPDATE users SET postal_code = ? WHERE id = ?",
                AdAgeTestUsers.corrupt(encryptionService.encrypt(RegionTestFixture.CHIYODA_POSTAL)), broken.getId());

        assertThatCode(() -> backfill.execute()).doesNotThrowAnyException();

        assertThat(regionRaw(before.getId())).as("前の利用者は反映").containsEntry("city_code_hash", encryptionService.hmac("13101"));
        assertThat(regionRaw(after.getId())).as("後の利用者も反映").containsEntry("city_code_hash", encryptionService.hmac("13104"));
        assertThat(regionRaw(broken.getId())).as("壊れた行は書き換えない").containsEntry("city_code_hash", null);
    }

    @Test
    @DisplayName("AC-9: 郵便番号が無いのに地域が残る利用者は4列 NULL に戻る")
    void ac9_郵便番号なしで地域が残る行はNULLに戻る() {
        UserEntity orphan = fx.user("JP", "ja", null, "13", "13101");

        backfill.execute();

        assertThat(fx.region(orphan.getId())).isEqualTo(RegionTestFixture.Region.NONE);
    }

    /** DB の失敗は、対象1行の UPDATE だけを拒むトリガで実物の SQL 失敗として起こす。 */
    @Test
    @DisplayName("AC-9: 1行の書き込みが DB で失敗しても、前後の利用者は反映され、バッチは例外で止まらない")
    void ac9_DB失敗の1行があっても他は進む() {
        UserEntity before = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        UserEntity failing = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        UserEntity after = fx.user(null, "ja", RegionTestFixture.SHINJUKU_POSTAL, null, null);
        jdbc.execute("CREATE TRIGGER cmp1824_fail_update BEFORE UPDATE ON users FOR EACH ROW "
                + "IF NEW.id = " + failing.getId() + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1824'; END IF");
        try {
            assertThatCode(() -> backfill.execute()).doesNotThrowAnyException();
        } finally {
            jdbc.execute("DROP TRIGGER cmp1824_fail_update");
        }

        assertThat(fx.region(before.getId())).as("前の利用者は反映").isEqualTo(fx.expected("13", "13101"));
        assertThat(fx.region(after.getId())).as("後の利用者も反映").isEqualTo(fx.expected("13", "13104"));
        assertThat(fx.region(failing.getId())).as("失敗した行はそのまま").isEqualTo(RegionTestFixture.Region.NONE);
    }

    @Test
    @DisplayName("読んでから書くまでに郵便番号が変わった行は書かず、飛ばした件数を返す")
    void 値が変わった行は飛ばして件数を返す() {
        UserEntity user = fx.user(null, "ja", RegionTestFixture.CHIYODA_POSTAL, null, null);
        UserRegionCodeTxService.Source source = txService.readSources(List.of(user.getId())).get(0);
        jdbc.update("UPDATE users SET postal_code = ? WHERE id = ?",
                encryptionService.encrypt(RegionTestFixture.SHINJUKU_POSTAL), user.getId());

        int skipped = txService.write(List.of(
                new UserRegionCodeTxService.Update(source, new RegionCodes("13", "13101"))));

        assertThat(skipped).isEqualTo(1);
        assertThat(fx.region(user.getId())).isEqualTo(RegionTestFixture.Region.NONE);
    }

    /**
     * N=50 と N=500 で SELECT 文の数（ドライバ層で捕捉）を比べる。利用者ごとのマスタ参照・再読込があると
     * 差が 450 前後になる。チャンク境界の増加分（他試験の残留行で1チャンク増える等）だけを許す。
     */
    @Test
    @DisplayName("AC-15: バックフィルの問い合わせ回数（マスタ参照を含む SELECT）が利用者数 N に比例しない（N=50 と N=500）")
    void ac15_バックフィルの問い合わせ回数はNに比例しない() {
        int selects50 = measureBackfillSelects(50);
        fx.cleanUp();
        int selects500 = measureBackfillSelects(500);

        assertThat(selects500 - selects50)
                .as("N=50: %d 文, N=500: %d 文。差は N に比例しない（チャンク増分のみ）", selects50, selects500)
                .isLessThanOrEqualTo(10);
    }

    // ------------------------------------------------------------------

    private int measureBackfillSelects(int n) {
        List<Long> ids = new ArrayList<>();
        List<String> postals = List.of(RegionTestFixture.CHIYODA_POSTAL, RegionTestFixture.SHINJUKU_POSTAL,
                RegionTestFixture.TSURUMI_POSTAL, RegionTestFixture.YOKOHAMA_NAKA_POSTAL);
        for (int i = 0; i < n; i++) {
            ids.add(fx.user(null, "ja", postals.get(i % postals.size()), null, null).getId());
        }
        List<String> statements;
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            backfill.execute();
            statements = window.statements();
        }
        Map<String, String> cityHashByPostal = Map.of(
                RegionTestFixture.CHIYODA_POSTAL, encryptionService.hmac("13101"),
                RegionTestFixture.SHINJUKU_POSTAL, encryptionService.hmac("13104"),
                RegionTestFixture.TSURUMI_POSTAL, encryptionService.hmac("14101"),
                RegionTestFixture.YOKOHAMA_NAKA_POSTAL, encryptionService.hmac("14104"));
        for (int i = 0; i < n; i++) {
            assertThat(regionRaw(ids.get(i)).get("city_code_hash"))
                    .as("N=%d の %d 人目が反映されている（前提）", n, i)
                    .isEqualTo(cityHashByPostal.get(postals.get(i % postals.size())));
        }
        return (int) statements.stream()
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> s.contains("select"))
                .count();
    }

    private Map<String, Object> regionRaw(Long userId) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT prefecture_code_hash, city_code_hash FROM users WHERE id = ?", userId);
        Map<String, Object> lower = new HashMap<>();
        row.forEach((k, v) -> lower.put(k.toLowerCase(Locale.ROOT), v));
        return lower;
    }
}
