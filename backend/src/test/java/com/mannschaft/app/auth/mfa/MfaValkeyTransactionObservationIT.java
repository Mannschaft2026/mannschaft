package com.mannschaft.app.auth.mfa;

import com.mannschaft.app.auth.MfaVerificationMethod;
import com.mannschaft.app.auth.dto.RegenerateBackupCodesRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.reset;

/**
 * CMP-261021-1340 AC5: 本人のTOTPによるバックアップコード再生成とDB外状態の代表観測。
 *
 * <p>実SpringのService proxy・実MySQLと専用Testcontainers Valkey（自動ポート）を使う。
 * 共通構成のStringRedisTemplate宣言はモックのまま、opsForValue（SET NX・INCRを含む）と
 * expire/getExpireのみ実Lettuceへ委譲する。HTTP・ブラウザ・非モック実機E2Eの証拠ではない。
 * 新しいSpring context構成、外部メール配送、共有Valkey接続は追加しない。</p>
 *
 * <p>既存の通常処理を固定するcharacterizationであり、初回からgreenを想定する。
 * 有効な本人確認を一度行い、テスト専用業務TXを明示rollbackまたはcommitする。
 * DBのバックアップコードはrollbackで復元する一方、Valkeyの使用済み印・試行カウンタは
 * DB TXの対象外である現状を観測する。再試行や認証回避は扱わない。
 * rollback時の利用者向け挙動やDB/Valkey間の補償方式を新たな仕様として定める試験ではない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MfaValkeyTransactionObservationIT extends MfaDisableRecoveryItSupport {

    @SuppressWarnings("resource")
    private static final GenericContainer<?> VALKEY = new GenericContainer<>(
            DockerImageName.parse("valkey/valkey:8-alpine")).withExposedPorts(6379);
    private static LettuceConnectionFactory connectionFactory;

    @Autowired private PlatformTransactionManager transactionManager;
    private StringRedisTemplate realRedis;
    private String usedKey;
    private String rateKey;

    @BeforeEach
    void 実Valkeyへの対象操作の委譲を設定する() {
        if (!VALKEY.isRunning()) {
            VALKEY.start();
            connectionFactory = new LettuceConnectionFactory(VALKEY.getHost(), VALKEY.getMappedPort(6379));
            connectionFactory.afterPropertiesSet();
            connectionFactory.start();
        }
        realRedis = new StringRedisTemplate(connectionFactory);
        realRedis.afterPropertiesSet();
        // 基底の@BeforeEachが入れる代役を、本試験の対象操作だけ実接続へ切り替える。
        reset(redisTemplate);
        given(redisTemplate.opsForValue()).willReturn(realRedis.opsForValue());
        given(redisTemplate.expire(anyString(), anyLong(), any(TimeUnit.class)))
                .willAnswer(i -> realRedis.expire((String) i.getArgument(0),
                        (Long) i.getArgument(1), (TimeUnit) i.getArgument(2)));
        given(redisTemplate.getExpire(anyString(), any(TimeUnit.class)))
                .willAnswer(i -> realRedis.getExpire((String) i.getArgument(0), (TimeUnit) i.getArgument(1)));
    }

    @ParameterizedTest(name = "業務TX rollback={0}")
    @ValueSource(booleans = {false, true})
    void 本人の正常操作でDB境界と実Valkeyの有限TTLを観測する(boolean rollback) {
        MfaUser owner = createTotpUser();
        String originalCodes = backupCodesJson(owner.userId());
        String code = currentTotp(owner.totpSecret());
        usedKey = TOTP_USED_KEY_PREFIX + owner.userId() + ":" + code;
        rateKey = "mannschaft:auth:mfa_regenerate_attempt:" + owner.userId();
        assertThat(Boolean.TRUE.equals(realRedis.hasKey(usedKey))).isFalse();
        assertThat(Boolean.TRUE.equals(realRedis.hasKey(rateKey))).isFalse();

        TransactionTemplate observer = new TransactionTemplate(transactionManager);
        observer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        observer.setReadOnly(true);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            var response = auth2faService.regenerateBackupCodes(owner.userId(),
                    new RegenerateBackupCodesRequest(null, MfaVerificationMethod.TOTP, code));
            assertThat(response.getData().getBackupCodes().size()).isEqualTo(8);
            twoFactorAuthRepository.flush();
            assertThat(originalCodes.equals(backupCodesJson(owner.userId()))).isFalse();
            // 独立したTXから旧行を読む。秘密値そのものは失敗メッセージにも出さない。
            assertThat(observer.<Boolean>execute(ignored ->
                    originalCodes.equals(backupCodesJson(owner.userId())))).isTrue();
            assertRealValkeyState(readRealValkeyState());
            if (rollback) {
                status.setRollbackOnly();
            }
        });

        ValkeyState observed;
        try {
            observed = readRealValkeyState();
        } finally {
            if (!rollback) {
                // commit後はassertion失敗時も所有監査行の作成完了を待ってからcleanupする。
                awaitAudit(owner.userId(), "MFA_BACKUP_CODES_REGENERATED", 1);
            }
        }
        assertThat(observer.<Boolean>execute(ignored ->
                originalCodes.equals(backupCodesJson(owner.userId())))).isEqualTo(rollback);
        assertRealValkeyState(observed);
    }

    /** 短いTTLは監査待ちの前に採取し、待機時間をTTLの判定へ混ぜない。 */
    private ValkeyState readRealValkeyState() {
        return new ValkeyState("1".equals(realRedis.opsForValue().get(usedKey)),
                realRedis.getExpire(usedKey, TimeUnit.SECONDS),
                "1".equals(realRedis.opsForValue().get(rateKey)),
                realRedis.getExpire(rateKey, TimeUnit.SECONDS));
    }

    private void assertRealValkeyState(ValkeyState observed) {
        assertThat(observed.used()).isTrue();
        assertThat(observed.usedTtl()).isBetween(1L, 90L);
        assertThat(observed.rate()).isTrue();
        assertThat(observed.rateTtl()).isBetween(1L, 900L);
    }

    /** 秘密値を持たないDB外状態の観測値。 */
    private record ValkeyState(boolean used, Long usedTtl, boolean rate, Long rateTtl) { }

    @AfterEach
    void 所有キーだけを後始末する() {
        if (realRedis != null) {
            if (usedKey != null) {
                realRedis.delete(usedKey);
            }
            if (rateKey != null) {
                realRedis.delete(rateKey);
            }
        }
    }

    @AfterAll
    static void 専用接続と専用コンテナを閉じる() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
        if (VALKEY.isRunning()) {
            VALKEY.stop();
        }
    }
}
