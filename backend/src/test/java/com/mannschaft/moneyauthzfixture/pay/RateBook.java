package com.mannschaft.moneyauthzfixture.pay;

/**
 * fixture: static メソッドだけを持つ interface（検分 高-1）。
 *
 * <p>{@link #rate} は static なので、実装クラス {@link RateBookService} の同名・同引数のインスタンスメソッドとは
 * 継承関係に無い独立したメソッド。{@code client.RateBookClient} はこの static を呼ぶが、それは実装クラスの
 * インスタンスメソッドの呼び出し元にならない。</p>
 */
public interface RateBook {

    static long rate(Long id) {
        return id == null ? 0L : id;
    }
}
