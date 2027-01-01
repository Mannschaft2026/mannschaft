-- F10.1 / CMP-261224-2207: 稼働モードの切替を入れる前から ACTIVE の予定は利用者へ影響していなかった。
-- 配備した時点で「実施中」と扱わないよう COMPLETED にする。稼働モードは NORMAL のまま変えない。
UPDATE maintenance_schedules
SET status = 'COMPLETED', updated_at = UTC_TIMESTAMP()
WHERE status = 'ACTIVE';
