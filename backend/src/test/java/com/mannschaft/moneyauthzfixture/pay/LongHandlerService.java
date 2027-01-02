package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: 総称 override。{@code client.HandlerClient} は {@code Handler<Long>} として呼ぶので、呼び出しの宛先は
 * 消去後の {@code Handler.handle(Object)} になる。bridge が覆う上位型の宣言を経由した呼び出しとして救済される
 * （陣立て書 §2.5・AC-6(e)）。bridge そのものは対象メソッドに含めない。
 */
@Service
public class LongHandlerService implements Handler<Long> {

    @Override
    public void handle(Long value) {
        if (value == null) {
            throw new IllegalArgumentException("value");
        }
    }
}
