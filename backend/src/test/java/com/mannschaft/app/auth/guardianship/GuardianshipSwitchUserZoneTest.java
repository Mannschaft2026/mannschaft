package com.mannschaft.app.auth.guardianship;

import com.mannschaft.app.auth.dto.SwitchableChildrenResponse;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.auth.service.ParentalConsentService;
import com.mannschaft.app.family.service.CareLinkService;
import com.mannschaft.app.proxy.repository.ProxyInputRecordRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;

/**
 * 後見切替の「満13歳の誕生日」封印が、子本人の users.timezone の暦日で判定されることの境界テスト。
 *
 * <p>注入 Clock は UTC（本番の utcClock と同じ）。未対応国（US）の子は満13歳誕生日（2026-12-02）で封印される。
 * タイムゾーン未設定・不正は Asia/Tokyo に倒す（UserZoneLocalDateTimeParser.userZoneOrDefault）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("GuardianshipSwitchService 子本人TZでの年齢判定境界")
class GuardianshipSwitchUserZoneTest {

    private static final Long GUARDIAN_ID = 100L;
    /** 13歳の誕生日は 2026-12-02。 */
    private static final String BIRTH = "2013-12-02";

    @Mock
    private ParentalConsentService parentalConsentService;
    @Mock
    private CareLinkService careLinkService;
    @Mock
    private UserRepository userRepository;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private ProxyInputRecordRepository proxyInputRecordRepository;

    private boolean allowedAt(String timezone, String utcInstant) {
        Clock utc = Clock.fixed(Instant.parse(utcInstant), ZoneOffset.UTC);
        JapanGuardianshipAgePolicy jp = new JapanGuardianshipAgePolicy();
        DefaultGuardianshipAgePolicy def = new DefaultGuardianshipAgePolicy();
        GuardianshipSwitchService service = new GuardianshipSwitchService(
                parentalConsentService, careLinkService, userRepository,
                new GuardianshipAgePolicyRegistry(List.of(jp, def), def),
                auditLogService, proxyInputRecordRepository, utc);

        UserEntity child = UserEntity.builder()
                .email("c@example.com").lastName("山田").firstName("子")
                .displayName("子").locale("en").timezone(timezone)
                .status(UserEntity.UserStatus.ACTIVE)
                .birthDate(BIRTH).countryCode("US").build();
        ReflectionTestUtils.setField(child, "id", 11L);
        given(parentalConsentService.listApprovedChildUserIds(GUARDIAN_ID)).willReturn(List.of(11L));
        given(careLinkService.listActiveParentWatchedRecipientIds(GUARDIAN_ID)).willReturn(List.of());
        given(userRepository.findByIdIn(anyCollection())).willReturn(List.of(child));

        SwitchableChildrenResponse r = service.listSwitchableChildren(GUARDIAN_ID);
        return r.children().size() == 1;
    }

    @Test
    @DisplayName("Kiritimati(+14): 現地0時で封印（UTCではまだ前日）")
    void kiritimati_sealedAtLocalMidnight() {
        assertThat(allowedAt("Pacific/Kiritimati", "2026-12-01T10:00:00Z")).isFalse();
    }

    @Test
    @DisplayName("Kiritimati(+14): 現地0時の1秒前は切替可")
    void kiritimati_allowedOneSecondBefore() {
        assertThat(allowedAt("Pacific/Kiritimati", "2026-12-01T09:59:59Z")).isTrue();
    }

    @Test
    @DisplayName("Pago_Pago(-11): UTCでは誕生日当日でも現地ではまだ前日なので切替可")
    void pagoPago_allowedWhileLocalDayBefore() {
        assertThat(allowedAt("Pacific/Pago_Pago", "2026-12-02T08:00:00Z")).isTrue();
    }

    @Test
    @DisplayName("Pago_Pago(-11): 現地0時で封印")
    void pagoPago_sealedAtLocalMidnight() {
        assertThat(allowedAt("Pacific/Pago_Pago", "2026-12-02T11:00:00Z")).isFalse();
    }

    @Test
    @DisplayName("TZ不正はAsia/Tokyoに倒す: JST0時で封印")
    void invalidTimezone_fallsBackToTokyoSealed() {
        assertThat(allowedAt("Not/AZone", "2026-12-01T15:00:00Z")).isFalse();
    }

    @Test
    @DisplayName("TZ不正はAsia/Tokyoに倒す: JST0時の1秒前は切替可")
    void invalidTimezone_fallsBackToTokyoAllowed() {
        assertThat(allowedAt("Not/AZone", "2026-12-01T14:59:59Z")).isTrue();
    }

    @Test
    @DisplayName("TZ未設定(null)もAsia/Tokyoに倒す")
    void nullTimezone_fallsBackToTokyo() {
        assertThat(allowedAt(null, "2026-12-01T15:00:00Z")).isFalse();
    }
}
