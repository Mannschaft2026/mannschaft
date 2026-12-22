package com.mannschaft.app.websocket.access;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.NonNull;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * 既存購読の再認可を他ノードへ配る Valkey Pub/Sub（relay 有効時だけ。CMP-261124-0159 PR-WS・§0 #3）。
 *
 * <p>失効を起こしたノードは自ノードの購読を直接再認可し、他ノードへは本チャネルで失効キーを配る。配信の遅延・欠落・
 * Valkey 不通があっても、送出ガードが Valkey の世代番号で旧許可を使わないため本文は届かない（届かないのは再認可だけで、
 * 落とすべき購読は次のフレームの送出時に外れる）。</p>
 */
@Slf4j
public class StompAccessRevocationRelay implements MessageListener {

    /** 失効キーを配るチャネル。 */
    public static final String CHANNEL = "mannschaft:ws:access-revoke";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final String nodeId;
    private final StompAccessRevoker revoker;

    public StompAccessRevocationRelay(StringRedisTemplate redisTemplate, ObjectMapper objectMapper, String nodeId,
                                      StompAccessRevoker revoker) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.nodeId = nodeId;
        this.revoker = revoker;
    }

    /** 失効キーを他ノードへ配る（失敗は記録だけ。送出ガードが世代で止める）。 */
    public void publish(Set<String> keys) {
        try {
            redisTemplate.convertAndSend(CHANNEL, objectMapper.writeValueAsString(new Notice(nodeId, List.copyOf(keys))));
        } catch (IOException | RuntimeException failure) {
            log.warn("WebSocket 失効通知を配れない（送出ガードの世代照合で旧許可は使わない）: {}",
                    failure.getClass().getSimpleName());
        }
    }

    @Override
    public void onMessage(@NonNull Message message, byte[] pattern) {
        Notice notice;
        try {
            notice = objectMapper.readValue(message.getBody(), Notice.class);
        } catch (IOException failure) {
            log.warn("WebSocket 失効通知を解釈できない（当該通知のみ破棄）");
            return;
        }
        if (notice.keys() == null || nodeId.equals(notice.origin())) {
            // 自ノード発は失効を起こした時点で再認可済み
            return;
        }
        revoker.revokeAsync(Set.copyOf(notice.keys()));
    }

    /**
     * 失効通知。
     *
     * @param origin 発信ノード ID
     * @param keys   失効キー
     */
    public record Notice(String origin, List<String> keys) {
    }
}
