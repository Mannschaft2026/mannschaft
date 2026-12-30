package com.mannschaft.moneyauthzfixture.pay;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;

/** fixture: M-A の中にある金額の Entity。M-A はパッケージ単位で網羅済みなので、AC-2 の母集団に入らない。 */
@Entity
public class PayLedgerEntity {

    @Id
    private Long id;

    private long amount;
}
