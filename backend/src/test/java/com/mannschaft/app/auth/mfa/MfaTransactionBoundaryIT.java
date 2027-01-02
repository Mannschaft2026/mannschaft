package com.mannschaft.app.auth.mfa;

import com.mannschaft.app.auth.MfaVerificationMethod;
import com.mannschaft.app.auth.dto.DisableTwoFactorRequest;
import com.mannschaft.app.auth.entity.MfaRecoveryTokenEntity;
import com.mannschaft.app.auth.repository.MfaRecoveryTokenRepository;
import com.mannschaft.app.auth.dto.RegenerateBackupCodesRequest;
import com.mannschaft.app.mail.outbox.EmailOutboxService;
import com.mannschaft.app.mail.outbox.EmailTransport;
import jakarta.persistence.EntityManager;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261021-1340: MFA 正常操作の成功監査・本人通知を実 commit / rollback で固定する回帰試験。
 *
 * <p>実 Spring proxy・専用 MySQL Testcontainer・実 Outbox を使う。Valkey は共通土台の代役であり、
 * DB 外の原子性や実 Valkey の保証は主張しない。外部メールの配送は行わない。
 * 現契約の characterization test なので初回から green でも製品コードは変更しない。</p>
 *
 * <p>同じ fixture で rollback の後に commit 対照を実行する。観測のたびに REQUIRES_NEW を開始し、
 * JPA 一次キャッシュと MySQL の既存 read-view を避ける。複数 worker の単一 sentinel に頼らず、
 * event-pool の active と queue の両方が空になるまで待ち、利用者単位の厳密な差分を読む。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Tag("integration")
@DisplayName("CMP-261021-1340 MFA 成功副作用のトランザクション境界")
class MfaTransactionBoundaryIT extends MfaDisableRecoveryItSupport {

    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    @Qualifier("event-pool")
    private ThreadPoolTaskExecutor eventPool;
    @Autowired
    private EmailOutboxService emailOutboxService;
    @Autowired
    private MfaRecoveryTokenRepository recoveryTokenRepository;

    @Test
    @DisplayName("TOTP 有効化: commit 前と rollback 後は副作用なし、commit 後は監査と本人通知が各1件")
    void TOTP有効化の成功副作用はコミット後だけ確定する() {
        long userId = createPlainUser();
        String secret = auth2faService.setupTotp(userId).getData().getSecret();
        List<String> secrets = new ArrayList<>(List.of(secret));
        createUnusedRecoveryToken(userId);
        AtomicInteger attempt = new AtomicInteger();
        assertBoundary(userId, () -> {
            // 使用済み印は DB rollback の外。次の通常有効ウィンドウを commit 対照に使う。
            String code = totpAt(secret, Instant.now().plusSeconds(30L * attempt.getAndIncrement()));
            secrets.add(code);
            return () -> secrets.addAll(auth2faService.verifyTotpSetup(userId, code).getData().getBackupCodes());
        }, Map.of("MFA_ENABLED", 1), Map.of("MFA_SECURITY_NOTICE", 1), secrets);
        assertThat(twoFactorEnabled(userId)).isTrue();
        assertThat(unusedRecoveryTokens(userId)).isZero();
        assertThat(latestAuditMetadata(userId, "MFA_ENABLED", "$.method")).isEqualTo("TOTP");
    }

    @Test
    @DisplayName("EMAIL 有効化: 同じ利用者の rollback と commit 対照で監査・本人通知を確認")
    void EMAIL有効化の成功副作用はコミット後だけ確定する() {
        long userId = createPlainUser();
        List<String> secrets = new ArrayList<>();
        createUnusedRecoveryToken(userId);
        AtomicInteger attempt = new AtomicInteger();
        assertBoundary(userId, () -> {
            // OTP は rollback では復活しない。代役時計で通常の再送待ちを経過させ再発行する。
            if (attempt.getAndIncrement() > 0) {
                valkey.advance(Duration.ofSeconds(61));
            }
            int before = outboxCount(userId, "MFA_EMAIL_OTP");
            auth2faService.startEmailSetup(userId);
            Map<String, String> payload = awaitOutboxPayloads(userId, "MFA_EMAIL_OTP", before + 1).get(before);
            String code = payload.values().stream()
                    .map(v -> Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)").matcher(v == null ? "" : v))
                    .filter(java.util.regex.Matcher::find).map(m -> m.group(1)).findFirst().orElseThrow();
            secrets.add(code);
            return () -> secrets.addAll(auth2faService.enableEmailTwoFactor(userId, code).getData().getBackupCodes());
        }, Map.of("MFA_ENABLED", 1), Map.of("MFA_SECURITY_NOTICE", 1), secrets);
        assertThat(twoFactorEnabled(userId)).isTrue();
        assertThat(unusedRecoveryTokens(userId)).isZero();
        assertThat(latestAuditMetadata(userId, "MFA_ENABLED", "$.method")).isEqualTo("EMAIL");
    }

    @Test
    @DisplayName("無効化: MFA 設定・回復トークン失効を rollback、commit 時だけ監査・本人通知")
    void 無効化の成功副作用はコミット後だけ確定する() throws Exception {
        MfaUser user = createTotpUser();
        auth2faService.validateMfaLogin(loginForMfaSession(user), MfaVerificationMethod.BACKUP_CODE,
                user.backupCodes().getFirst(), "198.18.0.1", USER_AGENT);
        requestRecoveryAndReadToken(user, loginForMfaSession(user));
        assertBoundary(user.userId(), () -> () -> auth2faService.disableTwoFactor(user.userId(),
                        new DisableTwoFactorRequest(PASSWORD, MfaVerificationMethod.BACKUP_CODE,
                                user.backupCodes().get(1))),
                Map.of("MFA_DISABLED", 1), Map.of("MFA_SECURITY_NOTICE", 1), user.backupCodes());
        assertThat(twoFactorRowCount(user.userId())).isZero();
        assertThat(activeRefreshTokenCount(user.userId())).isEqualTo(1);
        assertThat(unusedRecoveryTokens(user.userId())).isZero();
        assertThat(latestAuditMetadata(user.userId(), "MFA_DISABLED", "$.reason")).isEqualTo("USER");
    }

    @Test
    @DisplayName("バックアップコード使用: 消費・refresh 発行を rollback、commit 後だけ成功監査・本人通知")
    void バックアップコード使用の成功副作用はコミット後だけ確定する() {
        MfaUser user = createTotpUser();
        assertBoundary(user.userId(), () -> {
            String session = mfaSession(user);
            return () -> auth2faService.validateMfaLogin(session, MfaVerificationMethod.BACKUP_CODE,
                    user.backupCodes().getFirst(), "198.18.0.1", USER_AGENT);
        }, Map.of("MFA_BACKUP_CODE_USED", 1, "LOGIN_SUCCESS", 1),
                Map.of("MFA_SECURITY_NOTICE", 1), user.backupCodes());
        assertThat(backupCodeCount(user.userId())).isEqualTo(7);
        assertThat(activeRefreshTokenCount(user.userId())).isEqualTo(1);
    }

    @Test
    @DisplayName("再生成: rollback 後は元のハッシュ、commit 後は監査1件で本人通知を追加しない")
    void 再生成はコミット後だけ監査を保存し通知を追加しない() {
        MfaUser user = createTotpUser();
        assertBoundary(user.userId(), () -> () -> auth2faService.regenerateBackupCodes(user.userId(),
                        new RegenerateBackupCodesRequest(PASSWORD, null, null)),
                Map.of("MFA_BACKUP_CODES_REGENERATED", 1), Map.of(), user.backupCodes());
        assertThat(backupCodeCount(user.userId())).isEqualTo(8);
    }

    @Test
    @DisplayName("回復要求: 旧トークン失効・新規作成を rollback、commit 後だけ監査・回復メール")
    void 回復要求の成功副作用はコミット後だけ確定する() throws Exception {
        MfaUser user = createTotpUser();
        String session = loginForMfaSession(user);
        requestRecoveryAndReadToken(user, session);
        assertBoundary(user.userId(), () -> () -> auth2faService.requestMfaRecovery(session),
                Map.of("MFA_RECOVERY_REQUESTED", 1), Map.of("MFA_RECOVERY", 1), user.backupCodes());
        assertThat(unusedRecoveryTokens(user.userId())).isEqualTo(1);
    }

    @Test
    @DisplayName("回復確定: MFA・トークン使用/失効・refresh 更新を rollback、commit 後だけ成功副作用")
    void 回復確定の成功副作用はコミット後だけ確定する() throws Exception {
        MfaUser user = createTotpUser();
        // 既存 refresh の失効と新規発行の両方を観測する正常ログイン。
        auth2faService.validateMfaLogin(loginForMfaSession(user), MfaVerificationMethod.BACKUP_CODE,
                user.backupCodes().getFirst(), "198.18.0.1", USER_AGENT);
        String token = requestRecoveryAndReadToken(user, loginForMfaSession(user));
        assertBoundary(user.userId(), () -> () -> auth2faService.confirmMfaRecovery(token, "198.18.0.1", USER_AGENT),
                Map.of("MFA_DISABLED", 1, "MFA_RECOVERY_COMPLETED", 1, "LOGIN_SUCCESS", 1),
                Map.of("MFA_SECURITY_NOTICE", 1), List.of(token, user.totpSecret()));
        assertThat(twoFactorRowCount(user.userId())).isZero();
        assertThat(unusedRecoveryTokens(user.userId())).isZero();
        assertThat(refreshTokenCount(user.userId())).isEqualTo(2);
        assertThat(activeRefreshTokenCount(user.userId())).isEqualTo(1);
        assertThat(latestAuditMetadata(user.userId(), "MFA_DISABLED", "$.reason")).isEqualTo("RECOVERY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing.mannschaft.internal", "localhost"})
    @DisplayName("AC4 受信箱の無い宛先・enqueue 拒否でも無効化は commit され配送成功を作らない")
    void 宛先なしと登録拒否でもコミット済みの無効化を維持する(String domain) {
        MfaUser user = createTotpUser();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            var owner = userRepository.findById(user.userId()).orElseThrow();
            owner.updateEmail("mfa-tx-" + user.userId() + "@" + domain);
        });
        assertBoundary(user.userId(), () -> () -> auth2faService.disableTwoFactor(user.userId(),
                        new DisableTwoFactorRequest(PASSWORD, MfaVerificationMethod.BACKUP_CODE,
                                user.backupCodes().getFirst())),
                Map.of("MFA_DISABLED", 1), Map.of(), user.backupCodes());
        assertThat(twoFactorRowCount(user.userId())).isZero();
        assertThat(outboxCount(user.userId(), "MFA_SECURITY_NOTICE")).isZero();
    }

    @Test
    @DisplayName("AC4 送信境界が失敗しても commit 済みの無効化・成功監査を戻さず Outbox は SENT にしない")
    void 送信失敗でもコミット済みの無効化を維持しSENTにしない() {
        MfaUser user = createTotpUser();
        auth2faService.disableTwoFactor(user.userId(), new DisableTwoFactorRequest(
                PASSWORD, MfaVerificationMethod.BACKUP_CODE, user.backupCodes().getFirst()));
        awaitEventPoolIdle();
        State committed = observe(() -> state(user.userId()));
        Effects committedEffects = observe(() -> effects(user.userId()));
        assertThat(committed.twoFactor()).isEmpty();
        assertThat(committedEffects.audit()).containsEntry("MFA_DISABLED", 1);
        byte[] id = jdbcTemplate.queryForObject("SELECT id FROM email_outbox WHERE user_id = ?"
                + " AND template_kind = 'MFA_SECURITY_NOTICE'", byte[].class, user.userId());
        java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(id);
        java.util.UUID outboxId = new java.util.UUID(bytes.getLong(), bytes.getLong());
        Object target = AopTestUtils.getUltimateTargetObject(emailOutboxService);
        Object original = ReflectionTestUtils.getField(target, "emailTransport");
        AtomicInteger attempts = new AtomicInteger();
        // 既存 MfaEmailOutboxDeliveryIT と同じ外部送信境界だけを一時差替え、必ず復元する。
        EmailTransport failingTransport = (address, subject, html) -> {
            assertThat(address).isEqualTo(user.email());
            attempts.incrementAndGet();
            throw new IllegalStateException("CMP-261021-1340 テスト専用の送信失敗");
        };
        try {
            ReflectionTestUtils.setField(target, "emailTransport", failingTransport);
            emailOutboxService.processOne(outboxId);
        } finally {
            ReflectionTestUtils.setField(target, "emailTransport", original);
        }
        assertThat(attempts).as("未実行との混同を避ける送信境界の陽性対照").hasValue(1);
        Map<String, Object> delivery = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, sent_at, ses_message_id FROM email_outbox WHERE id = ?", id);
        assertThat(delivery.get("status")).isEqualTo("PENDING");
        assertThat(((Number) delivery.get("retry_count")).intValue()).isEqualTo(1);
        assertThat(delivery.get("sent_at")).isNull();
        assertThat(delivery.get("ses_message_id")).isNull();
        assertThat(observe(() -> state(user.userId()))).isEqualTo(committed);
        assertThat(observe(() -> effects(user.userId()))).isEqualTo(committedEffects);
    }

    /** 正常操作の結果を変更せず、外側の実 TX だけを rollback / commit する。 */
    private void assertBoundary(long userId, Supplier<Runnable> prepareOperation,
                                Map<String, Integer> auditDelta, Map<String, Integer> mailDelta,
                                List<String> secrets) {
        long otherUserId = createPlainUser();
        for (boolean rollback : List.of(true, false)) {
            Runnable operation = prepareOperation.get();
            awaitEventPoolIdle();
            State before = observe(() -> state(userId));
            Effects effectsBefore = observe(() -> effects(userId));
            State otherBefore = observe(() -> state(otherUserId));
            Effects otherEffects = observe(() -> effects(otherUserId));
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                Long connection = jdbcTemplate.queryForObject("SELECT CONNECTION_ID()", Long.class);
                assertThat(observe(() -> jdbcTemplate.queryForObject("SELECT CONNECTION_ID()", Long.class)))
                        .as("観測用 TX は業務 TX と別の実 MySQL 接続").isNotEqualTo(connection);
                operation.run();
                entityManager.flush();
                assertThat(state(userId)).as("操作が実際に DB 状態を変更した").isNotEqualTo(before);
                awaitEventPoolIdle();
                assertThat(observe(() -> state(userId))).as("commit 前の確定状態").isEqualTo(before);
                assertThat(observe(() -> effects(userId))).as("commit 前は成功副作用を増やさない")
                        .isEqualTo(effectsBefore);
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            awaitEventPoolIdle();
            State after = observe(() -> state(userId));
            Effects expected = rollback ? effectsBefore : new Effects(
                    add(effectsBefore.audit(), auditDelta), add(effectsBefore.outbox(), mailDelta));
            assertThat(observe(() -> effects(userId))).as("操作単位の厳密な成功監査・Outbox 差分")
                    .isEqualTo(expected);
            if (rollback) {
                assertThat(after).as("MFA・回復トークン・refresh の対象行が元に戻る").isEqualTo(before);
            } else {
                assertThat(after).as("同じ fixture の commit 対照は状態変更を確定する").isNotEqualTo(before);
            }
            assertThat(observe(() -> state(otherUserId))).isEqualTo(otherBefore);
            assertThat(observe(() -> effects(otherUserId))).as("別利用者に副作用を作らない").isEqualTo(otherEffects);
            observe(() -> {
                // rollback 側は上の厳密な差分 0 で担保し、宛先の実在は commit 対照で検査する。
                if (!rollback) {
                    for (String kind : mailDelta.keySet()) {
                        assertThat(outboxRecipients(userId, kind)).containsOnly(emailOf(userId));
                    }
                }
                jdbcTemplate.query("SELECT payload_json FROM email_outbox WHERE user_id = ?"
                                + " AND template_kind = 'MFA_SECURITY_NOTICE'", (rs, row) -> {
                            String payload = new String(encryptionService.decryptBytes(rs.getBytes(1)),
                                    java.nio.charset.StandardCharsets.UTF_8);
                            for (String secret : secrets) {
                                assertThat(payload.contains(secret)).as("本人通知に平文要素・回復トークンを含めない").isFalse();
                            }
                            return payload;
                        }, userId);
                return null;
            });
        }
    }

    /** 単一 sentinel でなく全 worker の完了を待つ。executor の実行方式は変更しない。 */
    private void awaitEventPoolIdle() {
        Awaitility.await().atMost(Duration.ofSeconds(20)).during(Duration.ofMillis(200))
                .until(() -> eventPool.getThreadPoolExecutor().getActiveCount() == 0
                        && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private <T> T observe(Supplier<T> query) {
        TransactionTemplate observer = new TransactionTemplate(transactionManager);
        observer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        observer.setReadOnly(true);
        return observer.execute(status -> query.get());
    }

    private State state(long userId) {
        return new State(
                jdbcTemplate.queryForList("SELECT id, method, is_enabled, totp_secret,"
                        + " CAST(backup_codes AS CHAR) AS backup_codes, verified_at FROM two_factor_auth"
                        + " WHERE user_id = ? ORDER BY id", userId),
                jdbcTemplate.queryForList("SELECT id, token_hash, expires_at, used_at FROM mfa_recovery_tokens"
                        + " WHERE user_id = ? ORDER BY id", userId),
                jdbcTemplate.queryForList("SELECT id, token_hash, revoked_at FROM refresh_tokens"
                        + " WHERE user_id = ? ORDER BY id", userId));
    }

    private Effects effects(long userId) {
        return new Effects(counts("SELECT event_type AS kind, COUNT(*) AS n FROM audit_logs WHERE user_id = ?"
                        + " AND (event_type LIKE 'MFA_%' OR event_type = 'LOGIN_SUCCESS') GROUP BY event_type", userId),
                counts("SELECT template_kind AS kind, COUNT(*) AS n FROM email_outbox WHERE user_id = ?"
                        + " AND template_kind LIKE 'MFA_%' GROUP BY template_kind", userId));
    }

    private Map<String, Integer> counts(String sql, long userId) {
        Map<String, Integer> counts = new HashMap<>();
        jdbcTemplate.query(sql, rs -> { counts.put(rs.getString("kind"), rs.getInt("n")); }, userId);
        return counts;
    }

    private Map<String, Integer> add(Map<String, Integer> before, Map<String, Integer> delta) {
        Map<String, Integer> after = new HashMap<>(before);
        delta.forEach((kind, count) -> after.merge(kind, count, Integer::sum));
        return after;
    }

    /** 有効化で失効対象になる既存の本人所有トークンを、通常のエンティティ fixture として保存する。 */
    private void createUnusedRecoveryToken(long userId) {
        recoveryTokenRepository.save(MfaRecoveryTokenEntity.builder()
                .userId(userId)
                .tokenHash(java.util.UUID.randomUUID().toString().replace("-", "").repeat(2))
                .expiresAt(java.time.LocalDateTime.now().plusHours(1))
                .build());
    }

    private int unusedRecoveryTokens(long userId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM mfa_recovery_tokens"
                + " WHERE user_id = ? AND used_at IS NULL", Integer.class, userId);
    }

    private String mfaSession(MfaUser user) {
        try {
            return loginForMfaSession(user);
        } catch (Exception failure) {
            throw new IllegalStateException("正常ログインの fixture 作成に失敗", failure);
        }
    }

    private record State(List<Map<String, Object>> twoFactor, List<Map<String, Object>> recovery,
                         List<Map<String, Object>> refresh) { }

    private record Effects(Map<String, Integer> audit, Map<String, Integer> outbox) { }
}
