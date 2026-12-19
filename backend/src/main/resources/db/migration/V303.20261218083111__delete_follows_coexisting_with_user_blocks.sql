-- CMP-261008-1704 PR-A（軍議案 §2.5・AC-18）: ブロックと併存している USER→USER のフォロー行を削除する。
-- F04.1 のとおり、ブロックが成立した時点で両方向のフォローは自動解除される（UserBlockService#block が同じ取引で削除する）。
-- この規則の導入前に作られた「ブロックとフォローの併存」を、ブロックのどちら向きについても両方向とも消す。
-- follower_type・followed_type がともに USER の行だけを対象にし、数値 ID が同じ TEAM・ORGANIZATION のフォロー行には触れない。
-- 冪等（2 回流しても結果は同じ）。
-- rollback: 削除したフォロー行は復元しない（ブロック中のフォローは仕様上存在してはならない状態であり、戻す先が無い）。

DELETE f FROM follows f
  JOIN user_blocks b
    ON (f.follower_id = b.blocker_id AND f.followed_id = b.blocked_id)
    OR (f.follower_id = b.blocked_id AND f.followed_id = b.blocker_id)
 WHERE f.follower_type = 'USER'
   AND f.followed_type = 'USER';
