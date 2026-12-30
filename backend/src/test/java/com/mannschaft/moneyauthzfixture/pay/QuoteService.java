package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: 名前と引数の個数が同じで型だけが違うオーバーロード（{@code java.lang.Long} と {@code long}）。
 *
 * <p>{@code client.QuoteBoxedClient} が {@code quote(Long)} だけを、{@code client.QuotePrimitiveClient} が
 * {@code quote(long)} だけを呼ぶ。取り込む呼び出し元を変えると、残る γ の行（凍結キー）が入れ替わる
 * （陣立て書 AC-5・AC-6(e)(f)(i)）。</p>
 */
@Service
public class QuoteService {

    /** 参照型の引数。 */
    public long quote(Long id) {
        return id == null ? 0L : id;
    }

    /** プリミティブ型の引数。 */
    public long quote(long id) {
        return id;
    }
}
