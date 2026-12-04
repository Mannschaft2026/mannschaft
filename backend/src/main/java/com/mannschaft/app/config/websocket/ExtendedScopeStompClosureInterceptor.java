package com.mannschaft.app.config.websocket;

import com.mannschaft.app.admin.service.FeatureFlagService;
import org.springframework.lang.NonNull;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;

import java.util.List;

/**
 * 先行リリースの範囲外機能の STOMP 閉鎖（陣 A2）。
 *
 * <p><b>試練の骨格</b>（テストのコンパイルに要る最小の宣言のみ。Bean 登録もしていない）。
 * 挙動は出陣で実装する。契約はテスト側が固める:</p>
 * <ul>
 *   <li>inbound（認証インターセプタの直後）: {@link #CLOSED_DESTINATIONS} に当たる SUBSCRIBE / SEND を、
 *       閉鎖キー {@code FEATURE_EXTENDED_SCOPE_ENABLED} が無効なら
 *       {@code StompRejectedException(StompErrorCode.FEATURE_DISABLED, ...)} で拒否する。</li>
 *   <li>outbound（先頭）: {@link #CLOSED_DESTINATIONS} に当たる配信（MESSAGE）を、閉鎖キーが無効なら破棄する（null を返す）。</li>
 *   <li>宛先表に当たらないフレーム、UNSUBSCRIBE / DISCONNECT / CONNECT では {@code isEnabled} を呼ばない。</li>
 * </ul>
 * <p>宛先表は {@code AntPathMatcher}（区切り {@code /}）のパターンとして解釈する。番人
 * {@code EarlyReleaseBackgroundClosureGuardTest} (f) が、範囲外パッケージの {@code "/topic/"}・{@code "/app/"}
 * リテラルと {@code @MessageMapping} 宛先がすべてこの表に当たることを検査する。</p>
 */
public class ExtendedScopeStompClosureInterceptor implements ChannelInterceptor {

    /** 閉鎖する STOMP 宛先（Ant パターン）。試練の骨格では空（出陣で埋める）。 */
    public static final List<String> CLOSED_DESTINATIONS = List.of();

    private final FeatureFlagService featureFlagService;

    public ExtendedScopeStompClosureInterceptor(FeatureFlagService featureFlagService) {
        this.featureFlagService = featureFlagService;
    }

    @Override
    public Message<?> preSend(@NonNull Message<?> message, @NonNull MessageChannel channel) {
        return message;
    }
}
