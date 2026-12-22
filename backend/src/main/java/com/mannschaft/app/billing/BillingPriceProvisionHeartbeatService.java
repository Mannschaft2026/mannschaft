package com.mannschaft.app.billing;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/** 通信の外で現世代の生存時刻だけを更新する短い独立トランザクション。 */
@Service
public class BillingPriceProvisionHeartbeatService {
    private final BillingPriceVersionRepository versions;
    private final Clock clock;
    private final boolean heartbeatEnabled;

    public BillingPriceProvisionHeartbeatService(BillingPriceVersionRepository versions, Clock clock) {
        this(versions, clock, true);
    }

    @Autowired
    public BillingPriceProvisionHeartbeatService(BillingPriceVersionRepository versions, Clock clock,
            @Value("${mannschaft.billing.price-revision-heartbeat-enabled:false}") boolean heartbeatEnabled) {
        this.versions = versions;
        this.clock = clock;
        this.heartbeatEnabled = heartbeatEnabled;
    }

    /** 現世代であれば true、既に失権していれば false。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean renew(UUID revisionId, long expectedLockVersion) {
        if (!heartbeatEnabled) {
            return true;
        }
        return versions.renewProvisionHeartbeat(revisionId, expectedLockVersion,
                clock.instant().truncatedTo(ChronoUnit.MICROS)) == 1;
    }
}
