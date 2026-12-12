package com.mannschaft.app.support.test.websocket;

import com.mannschaft.app.websocket.access.StompRevocationDelayHook;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;

/**
 * 既存購読の再認可を遅らせる・止める試験用の差し込み口（CMP-261124-0159 PR-WS・AC-0159-37(5)・AC-0159-95）。
 *
 * <p>テストのソースにだけ置き、{@code test} プロファイルでだけ登録する（本番の jar に入らない。番人
 * {@code WebSocketTeamDestinationCoverageTest}）。既定は何もしない。試験は使い終わったら {@link #reset()} で戻すこと
 * （コンテキストを共有する他の試験へ持ち越さない）。</p>
 */
@Component
@Profile("test")
public class TestStompRevocationDelayHook implements StompRevocationDelayHook {

    private volatile Duration delay = Duration.ZERO;
    private volatile boolean skip;

    /** 再認可を遅らせる。 */
    public void delay(Duration value) {
        this.delay = value;
    }

    /** 再認可を行わない（失効通知の欠落を模す）。 */
    public void skip(boolean value) {
        this.skip = value;
    }

    /** 既定（遅延なし・欠落なし）へ戻す。 */
    public void reset() {
        this.delay = Duration.ZERO;
        this.skip = false;
    }

    @Override
    public boolean beforeRevocation(Set<String> keys) {
        if (skip) {
            return false;
        }
        if (!delay.isZero()) {
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }
}
