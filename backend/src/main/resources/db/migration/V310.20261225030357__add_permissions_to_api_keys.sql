-- 発行時に選んだ権限（read:members など）を保存する列を足す。
-- これまで権限は発行の応答に出すだけで保存しておらず、管理画面の一覧では常に空になっていた。
-- 既存のキーは何を選んだか分からないので NULL のまま残す（画面では「—」になる。以後の更新で空配列になることがある）。
ALTER TABLE api_keys
    ADD COLUMN permissions JSON NULL COMMENT '発行時に選んだ権限の配列（表示用。NULLまたは空=記録なし）' AFTER scope_permission;
