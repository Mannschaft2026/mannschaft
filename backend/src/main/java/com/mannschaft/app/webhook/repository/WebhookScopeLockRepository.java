package com.mannschaft.app.webhook.repository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * スコープ単位で送信 Webhook・受信 Webhook・API キーの作成を直列化する。件数の上限は DB の制約で表せないので、
 * 「件数の確認 → 保存」を同じスコープで同時に走らせない。チーム・組織の行はほかのドメインの持ち物なのでロックせず、
 * MySQL の名前付きロックを使う。
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class WebhookScopeLockRepository {

    private static final int TIMEOUT_SECONDS = 10;

    private final JdbcTemplate jdbcTemplate;

    /**
     * 呼び出し側のトランザクションが終わる（コミットまたは巻き戻し）までスコープを占有する。コミット前に放すと、
     * 次の作成が保存前の件数を数えるため、解放は完了後に行う。待っている間に確定した行も数えられるよう、
     * 呼び出し側は READ COMMITTED で動かすこと。
     *
     * @return 取得できたら true、待ち時間を超えたら false
     */
    public boolean lockUntilTransactionEnds(String scopeType, Long scopeId) {
        String key = "webhook:" + scopeType + ":" + scopeId;
        Integer acquired = jdbcTemplate.queryForObject("SELECT GET_LOCK(?, ?)", Integer.class, key, TIMEOUT_SECONDS);
        if (!Integer.valueOf(1).equals(acquired)) {
            return false;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                // トランザクションの接続はまだ結び付いているので、取得した接続と同じ接続で放せる
                Integer released = jdbcTemplate.queryForObject("SELECT RELEASE_LOCK(?)", Integer.class, key);
                if (!Integer.valueOf(1).equals(released)) {
                    log.error("Webhook のスコープの占有を解放できませんでした: key={}, result={}", key, released);
                }
            }
        });
        return true;
    }
}
