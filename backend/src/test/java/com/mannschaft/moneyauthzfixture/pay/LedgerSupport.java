package com.mannschaft.moneyauthzfixture.pay;

/** fixture: {@code @Service} でない抽象の親クラス。public メソッドは子の金銭 Service に継承される（陣立て書 AC-6(e)）。 */
public abstract class LedgerSupport {

    /** 継承される public メソッド。認可なし・呼び出し元なし → 子の有効な公開メソッドとして γ 違反（宣言クラスはこのクラス）。 */
    public void purge(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("id");
        }
    }
}
