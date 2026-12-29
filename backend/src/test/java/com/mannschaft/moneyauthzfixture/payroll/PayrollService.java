package com.mannschaft.moneyauthzfixture.payroll;

import org.springframework.stereotype.Service;

/**
 * fixture: パッケージ名の先頭だけが M-A の {@code ...pay} と同じ別パッケージ。M-A に含めない
 * （パッケージの前方一致を文字列だけで判定すると誤って含めてしまう境界）。Repository も持たないので金銭系ではない。
 */
@Service
public class PayrollService {

    /** 金銭系でないので、認可も呼び出し元も無くても違反にしない。 */
    public void recalculate(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("id");
        }
    }
}
