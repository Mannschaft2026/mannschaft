package com.mannschaft.moneyauthzfixture.pay;

/**
 * fixture: {@code @Service} でない抽象の親クラスで、総称 interface {@link Settler} を {@code Long} で具体化する（検分 高-2）。
 *
 * <p>javac は bridge {@code settle(Object)} をこのクラスに作る。子の金銭 Service（{@link InheritedSettlerService}）は
 * {@link #settle} を上書きせずに継承するので、子自身には bridge が無い。</p>
 */
public abstract class LongSettlerSupport implements Settler<Long> {

    @Override
    public void settle(Long value) {
        if (value == null) {
            throw new IllegalArgumentException("value");
        }
    }
}
