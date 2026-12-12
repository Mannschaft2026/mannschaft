package com.mannschaft.app.supportaccess.entity;

import com.mannschaft.app.supportaccess.SupportAccessEventKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("閲覧記録 Entity: 新規作成は grant_id・target_user_id を必ず持つ（NULL は退会時の匿名化専用）")
class SupportAccessLogEntityTest {

    private static SupportAccessLogEntity.SupportAccessLogEntityBuilder<?, ?> base() {
        return SupportAccessLogEntity.builder().operatorUserId(1L).eventKind(SupportAccessEventKind.VIEW).occurredAt(Instant.now());
    }

    @Test
    @DisplayName("両方あれば保存できる")
    void acceptsBothLinks() {
        assertThatCode(() -> base().grantId(UUID.randomUUID()).targetUserId(2L).build().requireLinkOnCreate())
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("grant_id が NULL・target_user_id が NULL・両方 NULL の新規作成は拒否する")
    void rejectsMissingLinks() {
        assertThatThrownBy(() -> base().targetUserId(2L).build().requireLinkOnCreate()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> base().grantId(UUID.randomUUID()).build().requireLinkOnCreate()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> base().build().requireLinkOnCreate()).isInstanceOf(IllegalStateException.class);
        assertThat(base().build().getGrantId()).isNull();
    }
}
