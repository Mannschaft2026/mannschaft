-- 停止した価格準備を現世代の生存時刻で判定する。旧行はNULLのままband更新時刻を使う。
-- 旧workerの排出後にheartbeat機能を有効化し、それまでは既存の手動照合を維持する。
ALTER TABLE billing_price_versions
    ADD COLUMN provision_heartbeat_at DATETIME(6) NULL;
