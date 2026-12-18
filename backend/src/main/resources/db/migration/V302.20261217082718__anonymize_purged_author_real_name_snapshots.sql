-- CMP-261217-1530: 退会済み作者の本名スナップショット（author_real_name_snapshot）の救済匿名化。
-- これまで退会30日後の強匿名化（users 物理削除）で本名の写しを消していなかったため、users に存在しない作者の
-- 本名が投稿・コメントに残っている。「退会済みユーザー」に上書きする（F19.1 §11.1・F12.3 Phase 2）。
-- 作者 ID（孤児 ID）は変えない。作者 NULL の行・本名が元々 NULL の行・既に「退会済みユーザー」の行は触らない。
-- 論理削除済みの行も対象。updated_at を持つ表は updated_at = updated_at で自動更新を抑える。events は version を変えない。

-- 1. 名義切替ログの変更者は退会時に NULL にするため、NOT NULL を外す
ALTER TABLE team_name_disclosure_change_logs MODIFY COLUMN changed_by BIGINT NULL;
ALTER TABLE organization_name_disclosure_change_logs MODIFY COLUMN changed_by BIGINT NULL;

-- 1b. 退会者ごとの changed_by の NULL 化（publicview の強匿名化リスナー）が全走査にならないよう索引を張る
CREATE INDEX idx_tndcl_changed_by ON team_name_disclosure_change_logs (changed_by);
CREATE INDEX idx_ondcl_changed_by ON organization_name_disclosure_change_logs (changed_by);

-- 2. 本名の写しの匿名化
UPDATE blog_posts
   SET author_real_name_snapshot = '退会済みユーザー', updated_at = updated_at
 WHERE author_id IS NOT NULL
   AND author_real_name_snapshot IS NOT NULL
   AND author_real_name_snapshot <> '退会済みユーザー'
   AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = blog_posts.author_id);

UPDATE timeline_posts
   SET author_real_name_snapshot = '退会済みユーザー', updated_at = updated_at
 WHERE user_id IS NOT NULL
   AND author_real_name_snapshot IS NOT NULL
   AND author_real_name_snapshot <> '退会済みユーザー'
   AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = timeline_posts.user_id);

UPDATE events
   SET author_real_name_snapshot = '退会済みユーザー', updated_at = updated_at
 WHERE created_by IS NOT NULL
   AND author_real_name_snapshot IS NOT NULL
   AND author_real_name_snapshot <> '退会済みユーザー'
   AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = events.created_by);

UPDATE public_post_comments
   SET author_real_name_snapshot = '退会済みユーザー'
 WHERE author_id IS NOT NULL
   AND author_real_name_snapshot IS NOT NULL
   AND author_real_name_snapshot <> '退会済みユーザー'
   AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = public_post_comments.author_id);

-- 3. 名義切替ログの変更者が users に存在しなければ NULL
UPDATE team_name_disclosure_change_logs
   SET changed_by = NULL
 WHERE changed_by IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = team_name_disclosure_change_logs.changed_by);

UPDATE organization_name_disclosure_change_logs
   SET changed_by = NULL
 WHERE changed_by IS NOT NULL
   AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = organization_name_disclosure_change_logs.changed_by);
