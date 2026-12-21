package com.mannschaft.app.billing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/** 独立受付の境界・精度・対象外・DB失敗を固定する。 */
@ExtendWith(MockitoExtension.class)
class BillingContractPriceReconcileRequestRecorderTest {
    @Mock BillingContractPriceReconcileRepository repository;
    private final UUID id = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-10-01T01:02:03.123456789Z");
    private static final Instant STORED_NOW = Instant.parse("2026-10-01T01:02:03.123456Z");

    @Test
    void acceptedRequestUsesTheDatabaseMicrosecondPrecision() {
        given(repository.request(id, STORED_NOW)).willReturn(1);
        assertThat(recorder().record(id)).isTrue();
        verify(repository).request(id, STORED_NOW);
    }

    @Test
    void ineligibleContractDoesNotRequestAFastPathCheck() {
        assertThat(recorder().record(id)).isFalse();
    }

    @Test
    void databaseFailureIsNotReportedAsAnAcceptedRequest() {
        var failure = new IllegalStateException("database unavailable");
        given(repository.request(id, STORED_NOW)).willThrow(failure);
        assertThatThrownBy(() -> recorder().record(id)).isSameAs(failure);
    }

    @Test
    void recorderCommitsIndependentlyOfTheWebhookTransaction() throws Exception {
        var boundary = BillingContractPriceReconcileRequestRecorder.class.getMethod("record", UUID.class)
                .getAnnotation(Transactional.class);
        assertThat(boundary.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        assertThat(boundary.isolation()).isEqualTo(Isolation.READ_COMMITTED);
    }

    private BillingContractPriceReconcileRequestRecorder recorder() {
        return new BillingContractPriceReconcileRequestRecorder(repository, Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
