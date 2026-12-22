package com.mannschaft.app.auth.mfa;

import com.mannschaft.app.mail.outbox.EmailOutboxService;
import com.mannschaft.app.mail.outbox.EmailOutboxWorker;
import com.mannschaft.app.mail.outbox.EmailTransport;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import net.javacrumbs.shedlock.core.LockAssert;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 陣 A2・受け入れ条件 AC4（メール基盤の側）: 範囲外機能の閉鎖キーが<b>閉じていても</b>、
 * 範囲外パッケージ {@code mail} にあるメール配送ワーカー（{@link EmailOutboxWorker#poll()}、keep-running 区分 K1）は動き、
 * 範囲内の MFA メール（ログイン用 OTP）が実際に送られる。
 *
 * <p>{@code mail} は範囲外パッケージだが基盤（MFA・確認メールの唯一の送出経路）なので止めない
 * （scope-in への編入は A3）。A2 で範囲外の {@code @Scheduled} を閉鎖キーで止める際、ここを巻き込むと
 * ログインできなくなる。その退行を実配送まで通して固定する。手順は {@link MfaEmailOutboxDeliveryIT} と同じ
 * （送信境界だけ捕捉用に差し替え、Worker は同期で回す）。</p>
 */
@ExtendedScopeClosed
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("陣 A2 AC4: 閉鎖OFFでもメール配送ワーカーは動き MFA メールが届く")
class MfaEmailOutboxUnderClosureIT extends MfaEmailOtpItSupport {

    @Autowired
    private EmailOutboxService emailOutboxService;
    @Autowired
    private EmailOutboxWorker emailOutboxWorker;

    private Object outboxTarget;
    private EmailTransport originalTransport;

    @AfterEach
    void restoreTransport() {
        if (outboxTarget != null && originalTransport != null) {
            ReflectionTestUtils.setField(outboxTarget, "emailTransport", originalTransport);
        }
        outboxTarget = null;
        originalTransport = null;
    }

    @Test
    @DisplayName("(AC4) 閉鎖OFF: ログイン用OTPの outbox 行は Worker 処理後に SENT になり、本人宛に1通届く")
    void 閉鎖OFFでもMFAメールが届く() throws Exception {
        MfaEmailOutboxDeliveryIT.CapturingTransport capture = captureTransport();
        MfaUser u = totpUser();
        String session = loginForMfaSession(u);
        sendLoginOtpAndGetCode(u, session);
        UUID rowId = otpOutboxRows(u.userId()).get(0).id();

        drainWorkerUntilProcessed(rowId);

        assertThat(outboxStatus(rowId)).as("閉鎖OFFでもメール配送ワーカーが処理し SENT になる").isEqualTo("SENT");
        List<MfaEmailOutboxDeliveryIT.CapturingTransport.Sent> mails = capture.to(u.email());
        assertThat(mails).as("本人宛に 1 通").hasSize(1);
    }

    private MfaEmailOutboxDeliveryIT.CapturingTransport captureTransport() {
        outboxTarget = AopTestUtils.getUltimateTargetObject(emailOutboxService);
        originalTransport = (EmailTransport) ReflectionTestUtils.getField(outboxTarget, "emailTransport");
        MfaEmailOutboxDeliveryIT.CapturingTransport capture = new MfaEmailOutboxDeliveryIT.CapturingTransport();
        ReflectionTestUtils.setField(outboxTarget, "emailTransport", capture);
        return capture;
    }

    /** 実 Worker を、指定行が PENDING を抜けるまで同期で回す（{@link MfaEmailOutboxDeliveryIT} と同じ手順）。 */
    private void drainWorkerUntilProcessed(UUID outboxId) {
        LockAssert.TestHelper.makeAllAssertsPass(true);
        try {
            Awaitility.await("outbox 行が Worker 処理で PENDING を抜ける")
                    .pollInSameThread()
                    .atMost(Duration.ofSeconds(10))
                    .pollDelay(Duration.ZERO)
                    .pollInterval(Duration.ofMillis(250))
                    .until(() -> {
                        if ("PENDING".equals(outboxStatus(outboxId))) {
                            emailOutboxWorker.poll();
                        }
                        return !"PENDING".equals(outboxStatus(outboxId));
                    });
        } finally {
            LockAssert.TestHelper.makeAllAssertsPass(false);
        }
    }

    private String outboxStatus(UUID id) {
        ByteBuffer bb = ByteBuffer.allocate(16);
        bb.putLong(id.getMostSignificantBits());
        bb.putLong(id.getLeastSignificantBits());
        return jdbcTemplate.queryForObject("SELECT status FROM email_outbox WHERE id = ?", String.class, bb.array());
    }
}
