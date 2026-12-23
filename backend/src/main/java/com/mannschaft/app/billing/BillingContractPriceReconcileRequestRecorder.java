package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * 初回照合の受付を、Webhook の確定より先に独立コミットする。
 * 外側が対象契約を書き込む前に呼ぶ。書込後では外側自身の行ロックを待ってしまう。
 */
@Service
@RequiredArgsConstructor
public class BillingContractPriceReconcileRequestRecorder {
    private final BillingContractPriceReconcileRepository repository;
    private final Clock clock;

    /** 対象外の契約は false。DB 例外は握り潰さず、受信側で Stripe の再送へつなぐ。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean record(UUID contractId) {
        return repository.request(contractId, clock.instant().truncatedTo(ChronoUnit.MICROS)) == 1;
    }
}
