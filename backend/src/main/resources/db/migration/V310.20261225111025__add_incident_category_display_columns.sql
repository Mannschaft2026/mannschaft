-- インシデントカテゴリの説明・アイコン・テーマカラー・表示順を保存する列を追加する（F07.6 §3 incident_categories）。
-- 画面と API には入力欄・項目があったが、列が無く保存されていなかった。
-- 既存カテゴリは説明・アイコン・カラーが未設定（NULL）、表示順 0（同じ表示順は id の昇順なので、並びは従来と同じ）。
ALTER TABLE incident_categories
    ADD COLUMN description VARCHAR(500) NULL COMMENT 'カテゴリの説明' AFTER name,
    ADD COLUMN icon        VARCHAR(30)  NULL COMMENT 'アイコン（絵文字またはアイコン名）' AFTER description,
    ADD COLUMN color       VARCHAR(7)   NULL COMMENT 'テーマカラー（#RRGGBB）' AFTER icon,
    ADD COLUMN sort_order  INT NOT NULL DEFAULT 0 COMMENT '表示順（昇順）' AFTER is_active;
