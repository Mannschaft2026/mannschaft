package com.mannschaft.app.admin.batch;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * メンテナンス予定の自動遷移だけが使うスケジューラ（1スレッド）。
 *
 * <p>ほかの {@code @Scheduled} は、WebSocket ブローカーの {@code messageBrokerTaskScheduler}（CPU 数と同じスレッド数）を
 * 共有している。長いバッチがそこを埋めている間も、終了時刻に停止を解除できるように分ける。</p>
 */
@Configuration
public class MaintenanceTransitionSchedulerConfig {

    public static final String SCHEDULER = "maintenanceTransitionScheduler";

    /**
     * 名前で指定したときだけ使われるよう、型による解決の候補から外す。候補に入れると {@code TaskScheduler} が
     * 1つに決まらなくなり、ほかの全 {@code @Scheduled} が共有スケジューラから予備の1スレッドへ移ってしまう。
     */
    @Bean(name = SCHEDULER, autowireCandidate = false)
    public ThreadPoolTaskScheduler maintenanceTransitionScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("maintenance-transition-");
        return scheduler;
    }
}
