package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;

/**
 * OAuth ログインの state（ログイン CSRF 対策。CMP-261121-1332）。
 *
 * <p>認可 URL 生成時に推測不能な state を発行して Redis に保存（TTL 10 分。設定画面の連携フロー
 * {@code AuthOAuthLinkService} と同じ方針）し、同じ値を本人のブラウザへ HttpOnly Cookie で束縛する。
 * コールバックでは「クエリの state」「Cookie の state」「Redis の記録」の 3 者が揃うことを要求し、
 * 検証と同時に Redis の記録を消費する（再利用不可）。攻撃者が自分の認可コードを被害者のブラウザへ
 * 処理させても、被害者のブラウザには攻撃者の state に対応する Cookie が無いため拒否される。</p>
 */
@Service
@RequiredArgsConstructor
public class OAuthLoginStateService {

    /** 本人のブラウザへ束縛する Cookie 名。 */
    public static final String COOKIE_NAME = "oauth_login_state";
    static final String STATE_KEY_PREFIX = "mannschaft:oauth_login_state:";
    static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redisTemplate;

    /** 256bit の乱数から state を発行して保存し、その値を返す。 */
    public String issue() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        redisTemplate.opsForValue().set(STATE_KEY_PREFIX + state, "1", STATE_TTL);
        return state;
    }

    /**
     * state を検証して消費する。欠落・Cookie との不一致・期限切れ・使用済みはいずれも AUTH_090。
     *
     * @param queryState  コールバックのクエリで受けた state
     * @param cookieState 本人のブラウザに束縛した Cookie の state
     */
    public void verifyAndConsume(String queryState, String cookieState) {
        if (queryState == null || queryState.isBlank() || cookieState == null || cookieState.isBlank()
                || !MessageDigest.isEqual(
                        queryState.getBytes(StandardCharsets.UTF_8), cookieState.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(AuthErrorCode.AUTH_090);
        }
        // getAndDelete は原子的: 並行する 2 回目以降は null になり再利用を拒否できる
        String stored = redisTemplate.opsForValue().getAndDelete(STATE_KEY_PREFIX + queryState);
        if (stored == null) {
            throw new BusinessException(AuthErrorCode.AUTH_090);
        }
    }
}
