package com.mannschaft.moneyauthzfixture.pay;

/** fixture: 総称の interface。実装の {@code handle(Long)} に対して javac が bridge {@code handle(Object)} を作る。 */
public interface Handler<T> {

    void handle(T value);
}
