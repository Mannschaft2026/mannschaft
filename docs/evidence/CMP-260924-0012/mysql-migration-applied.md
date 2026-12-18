# CMP-260924-0012 実 MySQL への migration 適用記録

- 確認先: 開発用 MySQL（コンテナ `mannschaft-mysql`、ポート 3306、MySQL 8.0.46、DB `mannschaft`）
- 確認日時: 2026-12-18 04:16（UTC）。読み取りのみ（SELECT だけで、データ・スキーマは変更していない）
- 実装: PR #4540（実装 sha 1ddfe10712cc2b0a6c7dc94aa9895621d7bd94a3）、Backend CI run 44216981866（success）
- 適用した版: `V262.20261118004157__add_sender_type_to_direct_mail_logs_archive.sql`

## 1. flyway_schema_history

```sql
SELECT installed_rank, version, description, success FROM flyway_schema_history WHERE version = '262.20261118004157';
```

```
+----------------+--------------------+---------------------------------------------+---------+
| installed_rank | version            | description                                 | success |
+----------------+--------------------+---------------------------------------------+---------+
|           1257 | 262.20261118004157 | add sender type to direct mail logs archive |       1 |
+----------------+--------------------+---------------------------------------------+---------+
```

## 2. 4組の archive 表と本体表の列数

```sql
SELECT table_name, COUNT(*) AS column_count FROM information_schema.COLUMNS
WHERE table_schema='mannschaft' AND table_name IN ('content_reports','content_reports_archive','report_actions','report_actions_archive','direct_mail_logs','direct_mail_logs_archive','direct_mail_recipients','direct_mail_recipients_archive')
GROUP BY table_name ORDER BY table_name;
```

```
+--------------------------------+--------------+
| TABLE_NAME                     | column_count |
+--------------------------------+--------------+
| content_reports                |           16 |
| content_reports_archive        |           17 |
| direct_mail_logs               |           21 |
| direct_mail_logs_archive       |           22 |
| direct_mail_recipients         |           10 |
| direct_mail_recipients_archive |           11 |
| report_actions                 |            8 |
| report_actions_archive         |            9 |
+--------------------------------+--------------+
```

## 3. 列名の差（本体側だけ・archive 側だけ）

各組を `information_schema.COLUMNS` の列名で双方向に突き合わせた（`column_name NOT IN (相手表の列)` の UNION ALL。4組すべてを1文で実行）。

```
+------------------------+--------------------------------+-------------+--------------+
| base_table             | archive_table                  | COLUMN_NAME | diff         |
+------------------------+--------------------------------+-------------+--------------+
| content_reports        | content_reports_archive        | archived_at | archive only |
| report_actions         | report_actions_archive         | archived_at | archive only |
| direct_mail_logs       | direct_mail_logs_archive       | archived_at | archive only |
| direct_mail_recipients | direct_mail_recipients_archive | archived_at | archive only |
+------------------------+--------------------------------+-------------+--------------+
```

結果: 本体側だけの列は 0 件。archive 側だけの列は各組の `archived_at` のみ（archive の設計上の追加列で可）。4組とも本体の列はすべて archive にある。

## 4. 列型の差（参考。CMP-260924-0012 の検査範囲外）

```sql
SELECT a.table_name AS archive_table, a.column_name, a.column_type AS archive_type, b.column_type AS base_type
FROM information_schema.COLUMNS a JOIN information_schema.COLUMNS b
  ON b.table_schema=a.table_schema AND b.table_name=REPLACE(a.table_name,'_archive','') AND b.column_name=a.column_name
WHERE a.table_schema='mannschaft' AND a.table_name IN ('content_reports_archive','report_actions_archive','direct_mail_logs_archive','direct_mail_recipients_archive')
  AND a.column_type<>b.column_type;
```

```
+-------------------------+-------------+---------------+-----------+
| archive_table           | COLUMN_NAME | archive_type  | base_type |
+-------------------------+-------------+---------------+-----------+
| content_reports_archive | description | varchar(1000) | text      |
+-------------------------+-------------+---------------+-----------+
```

注記: `content_reports.description` は本体が `text`、archive が `varchar(1000)` で型が異なる。CMP-260924-0012 は列の存在だけを検査対象とし、型・NULL・DEFAULT・PK・索引・列順は範囲外（台帳の完了条件どおり）なので、この差は本件の合否に含めない。
