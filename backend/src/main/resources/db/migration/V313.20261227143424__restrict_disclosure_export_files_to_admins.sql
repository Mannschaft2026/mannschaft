-- CMP-261226-1810: 既存の重要事項説明書の出力ファイルを管理者以上だけに見せる（データ移行のみ。スキーマ変更なし）。
-- 新しい出力は DisclosureExportStorageService が同じ値を付ける。フォルダには付けない（会員が先に同名で作っていることがある）。
--   対象: disclosure_exports.shared_file_id が指す shared_files（論理削除済みの出力履歴・ファイルも含める）
--   未設定（NULL）だけでなく弱い値の行も上書きする
--   updated_at は変えない（列に ON UPDATE は無いが、将来付いても変わらないよう明示する）
--   冪等: 2 回目以降は 0 件更新になる
UPDATE shared_files f
SET f.min_visible_role = 'ADMINS_AND_ABOVE',
    f.updated_at = f.updated_at
WHERE f.id IN (SELECT e.shared_file_id FROM disclosure_exports e)
  AND (f.min_visible_role IS NULL OR f.min_visible_role <> 'ADMINS_AND_ABOVE');
