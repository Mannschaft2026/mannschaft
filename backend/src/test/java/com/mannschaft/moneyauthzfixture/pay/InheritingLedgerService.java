package com.mannschaft.moneyauthzfixture.pay;

import org.springframework.stereotype.Service;

/** fixture（M-A）: 親の public メソッドを上書きせずに継承するだけの金銭 Service。 */
@Service
public class InheritingLedgerService extends LedgerSupport {
}
