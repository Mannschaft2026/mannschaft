# タイムライン投票の票数汚染の検出（CMP-261216-0923）

## 背景

`POST /api/v1/timeline/posts/{postId}/poll/vote` は、かつて本文の `optionId` がその投稿の投票に属するかを確かめていなかった。
閲覧できる投稿の投票へ、別の投票（他テナントを含む）の選択肢 ID を指定すると、次の状態になる。

- `timeline_poll_votes` に、投票（`timeline_poll_id`）と選択肢の所属が食い違う行ができる
- 別の投票の選択肢の `timeline_poll_options.vote_count` が増える
- 投稿側の投票の `timeline_polls.total_vote_count` が増える

現在は、所属しない選択肢を 404（`TIMELINE_010`）で拒否する。本番には実データが無いため、票の補正 migration は作らない。

## 使い方

以下の 3 本は参照のみで、データを変更しない。どれも **0 件なら異常なし**。
試験 `TimelinePollOptionScopeContractIT` が、本書の SQL を読み取って正常・不整合の fixture で検証する。
`-- name:` の行は試験が SQL を取り出す目印なので、残すこと。

```sh
docker exec -i mannschaft-mysql mysql -u<ユーザー> -p <DB名> < 検出SQL.sql
```

## 検出 SQL

```sql
-- name: cross_poll_votes
-- 起点。投票と選択肢の所属が食い違う票
SELECT v.id AS vote_id,
       v.timeline_poll_id AS voted_poll_id,
       v.timeline_poll_option_id AS option_id,
       o.timeline_poll_id AS option_poll_id,
       v.user_id,
       v.created_at
FROM timeline_poll_votes v
JOIN timeline_poll_options o ON o.id = v.timeline_poll_option_id
WHERE o.timeline_poll_id <> v.timeline_poll_id
ORDER BY v.id;
```

```sql
-- name: option_count_mismatch
-- 選択肢の票数と、所属が正しい票の行数の不一致（汚染された選択肢はここに出る）
SELECT o.id AS option_id,
       o.timeline_poll_id AS poll_id,
       o.vote_count,
       COUNT(v.id) AS valid_vote_rows
FROM timeline_poll_options o
LEFT JOIN timeline_poll_votes v
  ON v.timeline_poll_option_id = o.id AND v.timeline_poll_id = o.timeline_poll_id
GROUP BY o.id, o.timeline_poll_id, o.vote_count
HAVING o.vote_count <> COUNT(v.id)
ORDER BY o.id;
```

```sql
-- name: poll_total_mismatch
-- 投票の総票数と、票の行数の不一致
SELECT p.id AS poll_id,
       p.total_vote_count,
       COUNT(v.id) AS vote_rows
FROM timeline_polls p
LEFT JOIN timeline_poll_votes v ON v.timeline_poll_id = p.id
GROUP BY p.id, p.total_vote_count
HAVING p.total_vote_count <> COUNT(v.id)
ORDER BY p.id;
```

## 結果の読み方

- `cross_poll_votes` に行があれば、本欠陥（または同等の直接書き込み）による汚染である。
- 2 本目・3 本目だけに行がある場合は、本欠陥以外（手作業の投入・削除など）でもカウンタと行数はずれうる。原因を調べてから扱う。
- 行が見つかったときは件数と内容を記録して上奏し、補正の要否を判断する（自動では直さない）。

## 調査記録

| 日付 | 対象 | cross_poll_votes | option_count_mismatch | poll_total_mismatch |
|---|---|---|---|---|
| 2026-12-22 | 開発DB（WSL の mannschaft-mysql、`mannschaft`。投票 0 件・選択肢 0 件・票 0 件） | 0 | 0 | 0 |
