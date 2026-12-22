package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.ParentalConsentLinkStatus;
import com.mannschaft.app.auth.entity.ParentalConsentLinkEntity;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.ParentalConsentLinkRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.mail.outbox.EmailOutboxService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261122-2356: 保護者同意の承認時の「承認者は18歳以上」判定は、承認者本人の {@code users.timezone} の
 * 暦日で行う（マスター裁可。JST 固定・UTC・JVM 既定ではない）。日付変更線をまたぐ TZ で境界を固定する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("保護者同意承認: 承認者の年齢は承認者の TZ の暦日で判定する（CMP-261122-2356）")
class ParentalConsentApproverAgeZoneTest {

    private static final Long PARENT_ID = 100L;
    private static final Long CHILD_ID = 200L;
    /** 承認者の 18 歳の誕生日は 2026-06-15（承認者 TZ の暦日）。 */
    private static final String PARENT_BIRTH_DATE = "2008-06-15";

    @Mock private ParentalConsentLinkRepository parentalConsentLinkRepository;
    @Mock private UserRepository userRepository;
    @Mock private AuthTokenService authTokenService;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private EmailOutboxService emailOutboxService;
    @Mock private PendingInviteStore pendingInviteStore;
    @Mock private Clock clock;

    @InjectMocks
    private ParentalConsentService service;

    private ParentalConsentLinkEntity givenApproval(String parentTimezone, String nowUtc) {
        when(clock.instant()).thenReturn(Instant.parse(nowUtc));
        when(authTokenService.hashToken("raw")).thenReturn("hash");
        ParentalConsentLinkEntity link = mock(ParentalConsentLinkEntity.class);
        when(link.getStatus()).thenReturn(ParentalConsentLinkStatus.PENDING);
        when(link.getExpiresAt()).thenReturn(LocalDateTime.now().plusDays(1));
        when(link.getChildUserId()).thenReturn(CHILD_ID);
        when(link.getParentEmail()).thenReturn("parent@example.com");
        when(parentalConsentLinkRepository.findChildUserIdByTokenHash("hash")).thenReturn(Optional.of(CHILD_ID));
        when(parentalConsentLinkRepository.findByTokenHashForUpdate("hash")).thenReturn(Optional.of(link));

        UserEntity parent = UserEntity.builder()
                .email("parent@example.com").lastName("山田").firstName("花子").displayName("hanako")
                .locale("ja").timezone(parentTimezone).birthDate(PARENT_BIRTH_DATE)
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(true).build();
        when(userRepository.findById(PARENT_ID)).thenReturn(Optional.of(parent));

        UserEntity child = mock(UserEntity.class);
        lenient().when(child.getEmail()).thenReturn("child@example.com");
        lenient().when(child.getDisplayName()).thenReturn("子ユーザー");
        lenient().when(child.getId()).thenReturn(CHILD_ID);
        lenient().when(userRepository.findByIdForUpdateIncludingDeleted(CHILD_ID)).thenReturn(Optional.of(child));
        return link;
    }

    @Test
    @DisplayName("Pacific/Kiritimati の承認者は現地の誕生日 0 時（UTC 前日 10:00）から承認できる")
    void キリティマティの承認者は現地誕生日から承認できる() {
        ParentalConsentLinkEntity link = givenApproval("Pacific/Kiritimati", "2026-06-14T10:00:00Z");

        service.approveParentalConsent("raw", PARENT_ID, "127.0.0.1");

        verify(link).approve(PARENT_ID);
    }

    @Test
    @DisplayName("Pacific/Kiritimati の承認者も現地の誕生日前日 23:59:59 は未成年 → AUTH_063")
    void キリティマティの承認者は現地前日は未成年() {
        ParentalConsentLinkEntity link = givenApproval("Pacific/Kiritimati", "2026-06-14T09:59:59Z");

        assertThatThrownBy(() -> service.approveParentalConsent("raw", PARENT_ID, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(AuthErrorCode.AUTH_063));
        verify(link, never()).approve(PARENT_ID);
    }

    @Test
    @DisplayName("Pacific/Pago_Pago の承認者は UTC で誕生日でも現地が前日（23:59）なら未成年 → AUTH_063")
    void パゴパゴの承認者は現地前日は未成年() {
        ParentalConsentLinkEntity link = givenApproval("Pacific/Pago_Pago", "2026-06-15T10:59:00Z");

        assertThatThrownBy(() -> service.approveParentalConsent("raw", PARENT_ID, "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(AuthErrorCode.AUTH_063));
        verify(link, never()).approve(PARENT_ID);
    }

    @Test
    @DisplayName("timezone 未設定の承認者は Asia/Tokyo とみなす（JST 0:00 = UTC 前日 15:00 から承認できる）")
    void TZ未設定の承認者はJST() {
        ParentalConsentLinkEntity link = givenApproval(null, "2026-06-14T15:00:00Z");

        service.approveParentalConsent("raw", PARENT_ID, "127.0.0.1");

        verify(link).approve(PARENT_ID);
    }
}
