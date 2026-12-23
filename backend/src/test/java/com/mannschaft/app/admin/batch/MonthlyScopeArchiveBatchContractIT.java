package com.mannschaft.app.admin.batch;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

/** 実コンテキストで月次アーカイブの登録と起動メタデータを検査する。バッチは実行しない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MonthlyScopeArchiveBatchContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private BatchEndpointRegistry registry;

    @Test
    @DisplayName("月次スコープアーカイブはJSTの毎月1日3時に単一ロックで登録される")
    void monthlyArchiveIsRegisteredWithScheduleAndLock() {
        var endpoints = registry.listAll().stream()
                .filter(endpoint -> "scope-inactivity-archive-monthly".equals(endpoint.name()))
                .toList();
        assertThat(endpoints).as("月次アーカイブの登録は1件").hasSize(1);
        var endpoint = endpoints.get(0);

        Scheduled[] schedules = endpoint.method().getAnnotationsByType(Scheduled.class);
        assertThat(schedules).as("スケジュールは1件").hasSize(1);
        assertThat(schedules[0].cron()).isEqualTo("0 0 3 1 * *");
        assertThat(schedules[0].zone()).isEqualTo("Asia/Tokyo");

        SchedulerLock lock = AnnotatedElementUtils.findMergedAnnotation(endpoint.method(), SchedulerLock.class);
        assertThat(lock).as("ShedLock が設定されている").isNotNull();
        assertThat(lock.name()).isNotBlank();
        assertThat(endpoint.schedulerLockName()).isEqualTo(lock.name());
        assertThat(registry.listAll().stream()
                .filter(other -> lock.name().equals(other.schedulerLockName())))
                .as("同じ ShedLock 名を持つ登録は1件").hasSize(1);
    }
}
