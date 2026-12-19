-- ⚠ 破壊的変更: 新規予約を停止し、未解放の予約をすべて閉じた後にだけ削除する。
DROP TABLE shift_budget_publication_operations;
DROP TABLE shift_budget_publication_executions;
