package com.mannschaft.app.common.ratelimit;

import java.util.Optional;

/**
 * レートリミットの制限主体キーを、呼び出し側が組んだキーから差し替える拡張点（kernel の SPI）。
 *
 * <p>{@link ValkeyRateLimiter} は業務ドメインを知らない。リクエストの実行主体が認証主体と一致しない文脈
 * （例: F10.9 サポート閲覧の代理中は認証主体が本人になる）では、各ドメインがこのインターフェースを実装した
 * Bean を置き、キーを差し替える。差し替えるキーが無いときは {@link Optional#empty()} を返す。
 * 複数の実装があるときは、{@code @Order}/{@code Ordered} に従う順で、最初に値を返したものを使う。</p>
 */
@FunctionalInterface
public interface RateLimitSubjectOverride {

    /**
     * 現在のスレッドの文脈で、呼び出し側のキーを置き換える制限主体キーを返す。
     *
     * @return 差し替えるキー。差し替えないときは空
     */
    Optional<String> overrideKey();
}
