package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link OAuthLoginStateService} の単体テスト（CMP-261121-1332 AC-1a / AC-1b）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OAuthLoginStateService 単体テスト")
class OAuthLoginStateServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private OAuthLoginStateService service;

    @BeforeEach
    void setUp() {
        service = new OAuthLoginStateService(redisTemplate);
        org.mockito.Mockito.lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
    }

    @Test
    @DisplayName("AC-1a: 発行した state は十分な長さの乱数で、TTL 10 分で Redis に保存され、毎回異なる")
    void issue_推測不能でRedisへ保存() {
        String a = service.issue();
        String b = service.issue();

        assertThat(a).hasSizeGreaterThanOrEqualTo(43).isNotEqualTo(b).matches("[A-Za-z0-9_-]+");
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(valueOps, org.mockito.Mockito.times(2)).set(key.capture(), eq("1"), eq(Duration.ofMinutes(10)));
        assertThat(key.getAllValues()).containsExactly(
                "mannschaft:oauth_login_state:" + a, "mannschaft:oauth_login_state:" + b);
    }

    @Test
    @DisplayName("AC-1c: クエリ・Cookie・Redis が揃えば検証でき、Redis の記録を消費する")
    void verifyAndConsume_正常() {
        given(valueOps.getAndDelete("mannschaft:oauth_login_state:s1")).willReturn("1");

        service.verifyAndConsume("s1", "s1");

        verify(valueOps).getAndDelete("mannschaft:oauth_login_state:s1");
    }

    @Test
    @DisplayName("AC-1b: クエリの state が無い／空なら拒否（Redis は触らない）")
    void verifyAndConsume_クエリ欠落() {
        assertThatThrownBy(() -> service.verifyAndConsume(null, "s1")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.verifyAndConsume(" ", "s1")).isInstanceOf(BusinessException.class);
        verify(valueOps, never()).getAndDelete(anyString());
    }

    @Test
    @DisplayName("AC-1b: Cookie が無い（別ブラウザ＝ログイン CSRF）なら拒否し、AUTH_090 を返す")
    void verifyAndConsume_Cookie欠落() {
        assertThatThrownBy(() -> service.verifyAndConsume("s1", null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.AUTH_090));
        verify(valueOps, never()).getAndDelete(anyString());
    }

    @Test
    @DisplayName("AC-1b: クエリと Cookie が不一致なら拒否（攻撃者の state を被害者が処理した場合）")
    void verifyAndConsume_不一致() {
        assertThatThrownBy(() -> service.verifyAndConsume("attacker", "victim"))
                .isInstanceOf(BusinessException.class);
        verify(valueOps, never()).getAndDelete(anyString());
    }

    @Test
    @DisplayName("AC-1b: 期限切れ・使用済み（Redis に無い）なら拒否")
    void verifyAndConsume_期限切れまたは再利用() {
        given(valueOps.getAndDelete("mannschaft:oauth_login_state:s1")).willReturn(null);

        assertThatThrownBy(() -> service.verifyAndConsume("s1", "s1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(AuthErrorCode.AUTH_090));
    }
}
