-- CMP-261208-0559: ブログ本文の列を TEXT から MEDIUMTEXT へ広げる
--
-- 本文の入力上限は 50000 字（CreateBlogPostRequest / UpdateBlogPostRequest / AutoSaveRequest の @Size(max = 50000)）だが、
-- 列が TEXT（最大 65535 バイト）だったため、和文（UTF-8 で 3 バイト/字）は 21846 字を超えると作成・PUT・自動保存・
-- リビジョン保存が Data truncation で 500 になっていた。入力上限は維持し、DB 側を MEDIUMTEXT（最大 16MB）へ広げる。
-- 50000 字は 4 バイト文字だけでも 200000 バイトで、MEDIUMTEXT に十分収まる。
--
-- 型だけを変える。NOT NULL・文字セット・照合順序（V175 で統一した utf8mb4_0900_ai_ci）は現状のまま明示し、
-- blog_posts の FULLTEXT 索引 ft_bp_title_body（title, body）は MEDIUMTEXT でもそのまま張られる。
-- 縮小ではないので既存データは失われない（列型の変更のため表の再構築を伴う）。
ALTER TABLE blog_posts
    MODIFY COLUMN body MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL;

ALTER TABLE blog_post_revisions
    MODIFY COLUMN body MEDIUMTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL;
