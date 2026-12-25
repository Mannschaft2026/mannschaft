package com.mannschaft.app.admin.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.admin.repository.MaintenanceModeStateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * このサーバーが見ている稼働モード（F10.1）。
 *
 * <p>最大 {@link #MEMORY_TTL} メモリに持ち、Valkey → DB の順に読む。どちらも読めなければ、最後に分かっていた状態を
 * 続ける。DB に状態の行が無いとき（Flyway を使わない構成）は通常稼働とみなす。</p>
 *
 * <p>TODO: 骨格のみ（CMP-261224-2207 第1陣で実装する）。現状は常に通常稼働を返す。</p>
 */
@Component
@RequiredArgsConstructor
public class MaintenanceModeStateHolder {

    /** 各サーバーへ伝える写しの Valkey キー。 */
    public static final String VALKEY_KEY = "mannschaft:maintenance:mode";

    /** Valkey の写しの有効期限。 */
    public static final Duration VALKEY_TTL = Duration.ofSeconds(30);

    /** 各サーバーがメモリに持つ最大時間。 */
    public static final Duration MEMORY_TTL = Duration.ofSeconds(5);

    private final MaintenanceModeStateRepository stateRepository;
    private final AdminMaintenanceScheduleRepository scheduleRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /** 現在の稼働モードを返す。メモリが新しければ Valkey も DB も読まない。 */
    public MaintenanceModeSnapshot current() {
        return MaintenanceModeSnapshot.NORMAL;
    }

    /** 次の {@link #current()} でメモリを使わずに読み直す。最後に分かっていた状態は、両方読めないときのために残す。 */
    public void expire() {
        // 骨格: 未実装
    }
}
