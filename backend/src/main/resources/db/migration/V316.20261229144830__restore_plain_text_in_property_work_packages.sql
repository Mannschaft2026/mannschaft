-- CMP-261229-1251: 物件履歴の題名・説明・経緯を平文へ戻す。
-- 旧実装が Jsoup で HTML エスケープして書いた値なので、1 段だけ戻せば一意に復元できる。
-- 利用者が入力した「&lt;」等は「&amp;lt;」で保存されているため、&amp; を最後に戻せば入力どおりになる。
-- 失われた改行、残ったタグ、タイムラインや重説書下書きへ複写済みの文字列は戻せない。
-- 数値参照は今の実装の保存時の扱いに合わせる。垂直タブ・改ページ（&#xb; &#xc;。Word の段落内改行など）は LF にし、
-- その他（タブ・LF・CR 以外の制御文字と孤立サロゲート）は除去する。
-- updated_at は自分自身を代入して据え置き、version は変えない。

UPDATE property_work_packages
   SET title = REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(
           REGEXP_REPLACE(
           REPLACE(REPLACE(title, '&#xb;', CHAR(10 USING utf8mb4)), '&#xc;', CHAR(10 USING utf8mb4)),
           '&#x([0-8ef]|1[0-9a-f]|d[89a-f][0-9a-f]{2});', '', 1, 0, 'c'),
           '&lt;', '<'), '&gt;', '>'), '&quot;', '"'), '&nbsp;', CHAR(0xC2A0 USING utf8mb4)), '&amp;', '&'),
       description = REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(
           REGEXP_REPLACE(
           REPLACE(REPLACE(description, '&#xb;', CHAR(10 USING utf8mb4)), '&#xc;', CHAR(10 USING utf8mb4)),
           '&#x([0-8ef]|1[0-9a-f]|d[89a-f][0-9a-f]{2});', '', 1, 0, 'c'),
           '&lt;', '<'), '&gt;', '>'), '&quot;', '"'), '&nbsp;', CHAR(0xC2A0 USING utf8mb4)), '&amp;', '&'),
       incident_narrative = REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(
           REGEXP_REPLACE(
           REPLACE(REPLACE(incident_narrative, '&#xb;', CHAR(10 USING utf8mb4)), '&#xc;', CHAR(10 USING utf8mb4)),
           '&#x([0-8ef]|1[0-9a-f]|d[89a-f][0-9a-f]{2});', '', 1, 0, 'c'),
           '&lt;', '<'), '&gt;', '>'), '&quot;', '"'), '&nbsp;', CHAR(0xC2A0 USING utf8mb4)), '&amp;', '&'),
       updated_at = updated_at
 WHERE REGEXP_LIKE(title, '&(lt|gt|quot|nbsp|amp|#x([0-8bcef]|1[0-9a-f]|d[89a-f][0-9a-f]{2}));', 'c')
    OR REGEXP_LIKE(description, '&(lt|gt|quot|nbsp|amp|#x([0-8bcef]|1[0-9a-f]|d[89a-f][0-9a-f]{2}));', 'c')
    OR REGEXP_LIKE(incident_narrative, '&(lt|gt|quot|nbsp|amp|#x([0-8bcef]|1[0-9a-f]|d[89a-f][0-9a-f]{2}));', 'c');
