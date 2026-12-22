package com.mannschaft.app.auth.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.BirthProfileErrorCode;
import com.mannschaft.app.auth.dto.BirthProfileUpdateRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.BirthProfileCommandRepository;
import com.mannschaft.app.auth.repository.BirthProfileConfirmationRepository;
import com.mannschaft.app.auth.repository.ParentalConsentLinkRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * CMP-261122-2356: 出生情報の補完（{@link BirthProfileRunner#update}）で「未成年なら保護者同意が要る」を判定する
 * 「今日」は、本人の {@code users.timezone} の暦日で決める（リクエスト文脈の TZ・UTC・JST 固定ではない）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BirthProfileRunner: 出生情報補完の未成年判定は本人 TZ の暦日（CMP-261122-2356）")
class BirthProfileRunnerAgeZoneTest {

    private static final Long USER_ID = 7L;
    /** 18 歳の誕生日は 2026-06-15（本人 TZ の暦日）。 */
    private static final String BIRTH_DATE = "2008-06-15";

    @Mock private UserRowLockService rowLock;
    @Mock private UserRepository users;
    @Mock private ParentalConsentLinkRepository parentalLinks;
    @Mock private BirthProfileCommandRepository commands;
    @Mock private BirthProfileConfirmationRepository confirmations;
    @Mock private EncryptionService encryption;
    @Mock private BirthProfileProofCodec proof;
    @Mock private BirthStyleCalculator calculator;
    @Mock private ObjectMapper mapper;
    @Mock private Clock clock;

    @InjectMocks
    private BirthProfileRunner runner;

    @AfterEach
    void clearContext() {
        TimezoneContextHolder.clear();
    }

    private void given(String userTimezone, String nowUtc) {
        when(clock.instant()).thenReturn(Instant.parse(nowUtc));
        when(rowLock.lock(USER_ID)).thenReturn(UserRowLockService.UserState.ACTIVE);
        UserEntity user = UserEntity.builder()
                .email("u@example.com").lastName("山田").firstName("太郎").displayName("taro")
                .locale("ja").timezone(userTimezone).status(UserEntity.UserStatus.ACTIVE).isSearchable(true).build();
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
        lenient().when(proof.keyId()).thenReturn("k1");
        lenient().when(encryption.hmac(anyString())).thenReturn("hmac");
        lenient().when(commands.findByUserIdAndCommandId(any(), any())).thenReturn(Optional.empty());
        // 有効な保護者同意（APPROVED）は無い
        lenient().when(parentalLinks.findByChildUserIdForUpdate(USER_ID)).thenReturn(List.of());
        // リクエスト文脈は未認証相当の UTC（本人 TZ を使うことの確認。文脈の TZ に引きずられない）
        TimezoneContextHolder.set(ZoneOffset.UTC);
    }

    private void update() {
        runner.update(USER_ID, UUID.randomUUID(),
                new BirthProfileUpdateRequest("山田", "太郎", "ヤマダ", "タロウ", BIRTH_DATE, 0L));
    }

    @Test
    @DisplayName("Pacific/Kiritimati の本人は現地の誕生日 0 時（UTC 前日 10:00）から成人扱い → 同意不要")
    void キリティマティは現地誕生日から成人() {
        given("Pacific/Kiritimati", "2026-06-14T10:00:00Z");
        assertThatCode(this::update).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Pacific/Pago_Pago の本人は UTC で誕生日でも現地が前日なら未成年 → PARENTAL_CONSENT_REQUIRED")
    void パゴパゴは現地前日は未成年() {
        given("Pacific/Pago_Pago", "2026-06-15T10:59:00Z");
        assertThatThrownBy(this::update)
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(BirthProfileErrorCode.PARENTAL_CONSENT_REQUIRED);
    }

    @Test
    @DisplayName("timezone 未設定の本人は Asia/Tokyo とみなす（JST 誕生日前日 23:59:59 は未成年）")
    void TZ未設定はJST() {
        given(null, "2026-06-14T14:59:59Z");
        assertThatThrownBy(this::update)
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(BirthProfileErrorCode.PARENTAL_CONSENT_REQUIRED);
    }

    @Test
    @DisplayName("本人 TZ で今日の生年月日は「未来」ではない（Kiritimati で UTC では明日の日付）")
    void 本人TZの今日は未来日ではない() {
        // Kiritimati 2026-06-15 05:00 = UTC 6/14 15:00。生年月日 2026-06-15 は UTC では未来だが本人 TZ では今日。
        given("Pacific/Kiritimati", "2026-06-14T15:00:00Z");
        assertThatThrownBy(() -> runner.update(USER_ID, UUID.randomUUID(),
                        new BirthProfileUpdateRequest("山田", "太郎", "ヤマダ", "タロウ", "2026-06-15", 0L)))
                // 0 歳なので未来日エラー（INVALID_INPUT）ではなく保護者同意エラーになる
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(BirthProfileErrorCode.PARENTAL_CONSENT_REQUIRED);
    }
}
