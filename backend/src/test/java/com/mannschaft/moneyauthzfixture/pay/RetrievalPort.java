package com.mannschaft.moneyauthzfixture.pay;

/** fixture: 宣言にも実装にも呼び出し元が無い interface（陣立て書 第2版 §2.5「interface の実装を一律に除外しない」）。 */
public interface RetrievalPort {

    String retrieve(String reference);
}
