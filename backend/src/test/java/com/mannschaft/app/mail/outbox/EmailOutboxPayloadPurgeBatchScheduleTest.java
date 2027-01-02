package com.mannschaft.app.mail.outbox;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261230-1648 試練 AC-9（起動条件）: 30日パージバッチ {@link EmailOutboxPayloadPurgeBatch} が毎日 03:00 JST に起動し、
 * 件数を区切って処理する（1 回の UPDATE を上限 1000 件以下に抑える）こと。
 *
 * <p>境界（ちょうど30日＝残す・30日+1秒＝消す）と全件処理は実 MySQL の {@code EmailOutboxPayloadPurgeBatchIT} が検査する。</p>
 */
@DisplayName("CMP-261230-1648 AC-9: 30日パージバッチの起動条件と区切り件数")
class EmailOutboxPayloadPurgeBatchScheduleTest {

    @Test
    @DisplayName("purge() は毎日 03:00（Asia/Tokyo）に @Scheduled で起動する")
    void 毎日3時JSTに起動する() throws Exception {
        Method purge = EmailOutboxPayloadPurgeBatch.class.getMethod("purge");
        Scheduled scheduled = AnnotatedElementUtils.findMergedAnnotation(purge, Scheduled.class);
        assertThat(scheduled).as("purge() に @Scheduled が付いている").isNotNull();
        assertThat(scheduled.cron()).as("毎日 03:00:00").isEqualTo("0 0 3 * * *");
        assertThat(scheduled.zone()).as("JST 基準").isEqualTo("Asia/Tokyo");
    }

    @Test
    @DisplayName("1 回に処理する件数は 1〜1000 件に区切る")
    void 件数を区切る() {
        assertThat(EmailOutboxPayloadPurgeBatch.BATCH_SIZE).isBetween(1, 1000);
    }
}
