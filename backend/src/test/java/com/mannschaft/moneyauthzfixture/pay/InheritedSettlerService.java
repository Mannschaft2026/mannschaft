package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/**
 * fixture（M-A）: 親 {@link LongSettlerSupport} が具体化した総称 override を継承するだけの金銭 Service（検分 高-2）。
 *
 * <p>{@code client.SettlerClient} と {@code web.SettlerEntryController} は {@code Settler<Long>} として呼ぶので、呼び出しの宛先は
 * 消去後の {@code Settler.settle(Object)} になる。親の bridge が覆う上位型の宣言を経由した呼び出しとして、γ の救済と
 * β1 の呼び出し元の照合の両方に反映されなければならない。</p>
 */
@Service
public class InheritedSettlerService extends LongSettlerSupport {
}
