package com.mannschaft.moneyauthzfixture.pay;

/** fixture: 総称の interface（検分 高-2）。親クラス {@link LongSettlerSupport} が具体化し、javac が親に bridge を作る。 */
public interface Settler<T> {

    void settle(T value);
}
