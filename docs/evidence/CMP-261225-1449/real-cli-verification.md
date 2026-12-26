# CMP-261225-1449 実機検証: 移行 CLI の旧 writer 残存接続判定

実装 PR #6364（マージコミット `61a2bd2a`）の `UserEmailRotationCoordinator.requireOldWriterStopped` を、実 BE で初期化した MySQL 8.0 に対して、実際の移行 CLI（`UserEmailRotationCli`。`./gradlew rotateUserEmailLookup` の本体）で動かした記録。モックは使っていない。

- 確認日時: 2026-12-26 01:30〜01:58 UTC
- 検証したコード: 修正後 = `61a2bd2a`（main）。比較の修正前 = `f0ebbdf9`（`61a2bd2a` の親。`DEFAULT_DISCONNECT_GRACE` を持たない）
- 実行環境: Linux のクラウド検証環境。Docker 上の `mysql:8.0`（コンテナ `cmp1449-mysql`、ホストのポート 33307、`--tmpfs`）と `valkey/valkey:8`（ポート 36379）。どちらも検証専用で、本陣・他担当のプロセスやポートは使っていない
- 鍵: 検証専用に新しく作った鍵（DB と鍵をセットで分離）。値は記録しない
- 筋書きのスクリプトと KILL 役: 末尾の付録 A・B

## 1. 実 BE で DB を初期化する

空の DB に対して BE を `SPRING_PROFILES_ACTIVE=local`、`SERVER_PORT=18080` で起動した。起動処理（`FlywayRepairConfig`）が Flyway の migration とメール列の移行を行った。

- `Started MannschaftApplication in 137.88 seconds`、`/actuator/health` は `{"status":"UP",...}`
- `flyway_schema_history` は 79 行、最新の版は `309.20261224133512`
- `user_email_key_metadata`: `active_slot=A`、`active_key_id=real-a`、`migration_state=SINGLE`、`migration_epoch=0`
- `users` の平文 `email` 列は削除済み。`email_ciphertext`・`email_lookup` は初期データの利用者 2 人とも設定済みで、`email_lookup_next` は空

BE を止めた直後、PROCESSLIST にはアプリのアカウント `mannschaft` の接続が 11 本残っていた。数秒後に 0 本になった。サーバー側の後片付けが切断より遅れるという、今回の修正の前提にした挙動である。

## 2. 保守の状態を作り、`begin` で DUAL へ進める（手順書 §1）

- 新しい writer `mail_writer@%` を作り、`mannschaft` スキーマへの SELECT/INSERT/UPDATE/DELETE を付与した
- 旧 writer `mannschaft@%` は書込み権を取り上げて `GRANT SELECT` だけにし、`ACCOUNT LOCK` した。`root@localhost` もロックし、管理接続は `root@%` だけにした
- `event_scheduler=OFF`、`offline_mode=ON`

```
[01:45:39.541] 状態=SINGLE epoch=0 予備列補完済み=0
[01:45:43.768] CLI(new) begin → 終了コード=0 所要=801ms 出力: epoch=1
[01:45:43.966] 状態=DUAL epoch=1 予備列補完済み=0
```

このあと `offline_mode=OFF` に戻した。`backfill` は writer が動いている状態で実行する段階であり、停止の証明を求めない。旧 writer の残存接続の判定が働く経路は、この `backfill` になる。

## 3. `backfill` で判定を確かめる

旧 writer の接続は、アカウントを一時的にロック解除して接続し、すぐ再ロックして作った。ロックしても既存の接続は切れない。

### A. 旧 writer の生きた接続が残っている → 拒否される（修正後）

```
[01:56:29.840] 旧 writer の接続を保持: ID=232（アカウントはロック済み）
[01:56:33.902] CLI(new) backfill → 終了コード=1 所要=4056ms 出力: メール照合鍵の保守処理に失敗しました。再実行の前に対象DBの状態と操作進捗を照会してください。
[01:56:34.105] 状態=DUAL epoch=1 予備列補完済み=0
```

既定の待ち上限 3 秒を待ってから拒否した。補完は 1 行も進んでいない。

### B. 判定中に旧 writer の接続が KILL される（修正前と修正後の比較）

CLI と同時に KILL 役を起動し、1.5 秒後に旧 writer の接続を KILL した。A の実測では、CLI は起動から約 0.7 秒で判定に入る。同じ操作を修正前と修正後で交互に 2 回ずつ行った。

```
[01:58:01.442] CLI(old) backfill → 終了コード=1 所要=1121ms 出力: メール照合鍵の保守処理に失敗しました。…
  [KILL役] KILL 364 at +1516ms
[01:58:05.153] CLI(new) backfill → 終了コード=0 所要=1637ms 出力: count=1 hasMore=true   （KILL 375 at +1511ms）
[01:58:05.383] 状態=DUAL epoch=1 予備列補完済み=1
[01:58:07.782] CLI(old) backfill → 終了コード=1 所要=1017ms 出力: メール照合鍵の保守処理に失敗しました。…
  [KILL役] KILL 386 at +1511ms
[01:58:11.470] CLI(new) backfill → 終了コード=0 所要=1641ms 出力: count=1 hasMore=false   （KILL 396 at +1508ms）
[01:58:11.694] 状態=DUAL epoch=1 予備列補完済み=2
```

- 修正前のコードは、接続がまだ見えている一瞬で判定して失敗した（2 回とも）
- 修正後のコードは、判定を始めた時点では見えていた接続が KILL で消えるのを待ち、通った（2 回とも）。利用者 2 人の予備列を 1 行ずつ補完した

### C. ロック済み旧 writer のログイン拒否の直後（修正後、5 回）

CI で落ちた経路と同じ形。拒否されたログインのスレッドが片付く前に `backfill` を実行した。

```
  拒否: Account is locked
[01:58:18.058] CLI(new) backfill → 終了コード=0 所要=778ms 出力: count=0 hasMore=false
  （同じ組を計 5 回。5 回とも終了コード=0）
[01:58:22.362] 状態=DUAL epoch=1 予備列補完済み=2
```

## 4. 観測した別の欠陥（この PR の範囲外）

停止の証明 `UserEmailRotationQuiescence.requireStopped` も、PROCESSLIST を一度だけ見て「自分以外の接続が 0 本」であることを求めている。`begin`・`verify`・`promote`・旧値の廃止など、writer の停止を前提にする操作がこれを使う。1 の BE 停止直後のように、切断済みの接続が数秒残っている間にこれらを実行すると、停止を証明できずに失敗しうる。今回の修正（旧 writer に限った判定）とは別の箇所なので、別の CMP として起票する。

## 5. 後片付け

検証コンテナ `cmp1449-mysql`・`cmp1449-valkey`、比較用の worktree、作業ディレクトリ（鍵を含む）は検証後に撤去する。

## 付録 A. 筋書きのスクリプト（real-cli-verify.sh）

作業ディレクトリ（`VERIFY_WORK_DIR`）に、検証専用の鍵を書いた `keys.env`、修正後と修正前のクラスパス `cp-new.txt`・`cp-old.txt`、KILL 役の `killer/` を置いて実行する。資格情報は使い捨ての検証コンテナ用の合成値だけで、鍵は `keys.env` から読む。

```bash
#!/bin/bash
# CMP-261225-1449 実機検証: 実 BE で初期化した DB に対し、移行 CLI を実際に動かす。
S=${VERIFY_WORK_DIR:?作業ディレクトリ（keys.env・cp-new.txt・cp-old.txt・killer/ を置く）を指定する}
R=$S
. $R/keys.env
export MANNSCHAFT_EMAIL_ROTATION_DB_HOST=127.0.0.1 MANNSCHAFT_EMAIL_ROTATION_DB_PORT=33307 \
  MANNSCHAFT_EMAIL_ROTATION_DB_SCHEMA=mannschaft MANNSCHAFT_EMAIL_ROTATION_DB_USER=root \
  MANNSCHAFT_EMAIL_ROTATION_DB_PASSWORD=root
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
export LANG=C.UTF-8 LC_ALL=C.UTF-8
OP=$(cat $R/op-id 2>/dev/null || (uuidgen | tr A-Z a-z | tee $R/op-id))
sql(){ docker run --rm -i --network host mysql:8.0 mysql -h127.0.0.1 -P33307 -uroot -proot -N "$@" 2>/dev/null; }
log(){ echo "[$(date -u +%H:%M:%S.%3N)] $*"; }
cli(){ local which=$1; shift; local t0=$(date +%s%N)
  java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "$(cat $R/cp-$which.txt)" com.mannschaft.app.auth.service.UserEmailRotationCli "$@" > $R/cli.out 2>&1; local rc=$?
  local ms=$(( ($(date +%s%N)-t0)/1000000 ))
  log "CLI($which) $1 → 終了コード=$rc 所要=${ms}ms 出力: $(grep -v 'Picked up' $R/cli.out | tr '\n' ' ')"; return $rc; }
old_count(){ sql -e "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE USER='mannschaft'"; }
state(){ sql mannschaft -e "SELECT CONCAT('状態=',migration_state,' epoch=',migration_epoch,' 予備列補完済み=',(SELECT COUNT(email_lookup_next) FROM users)) FROM user_email_key_metadata"; }
open_old(){ # 旧 writer の接続を1本開いたまま保持する（ロックは既存接続を切らない）
  sql -e "ALTER USER 'mannschaft'@'%' ACCOUNT UNLOCK"
  rm -f $R/fifo; mkfifo $R/fifo
  (docker run --rm -i --network host mysql:8.0 mysql -h127.0.0.1 -P33307 -umannschaft -pmannschaft mannschaft < $R/fifo >/dev/null 2>&1 &)
  exec 3>$R/fifo; echo "SELECT 1;" >&3
  for i in $(seq 1 50); do [ "$(old_count)" = 1 ] && break; sleep 0.2; done
  sql -e "ALTER USER 'mannschaft'@'%' ACCOUNT LOCK"
  OLD_ID=$(sql -e "SELECT ID FROM information_schema.PROCESSLIST WHERE USER='mannschaft'")
  log "旧 writer の接続を保持: ID=$OLD_ID（アカウントはロック済み）"; }
close_old(){ exec 3>&- 2>/dev/null; for i in $(seq 1 50); do [ "$(old_count)" = 0 ] && break; sleep 0.2; done; log "旧 writer の接続数=$(old_count)"; }
kill_when_locked(){ # CLI が移行ロックを取ったら 0.3 秒後に旧 writer の接続を KILL する監視手続き
  (sql verify_ops -e "CALL kill_when_locked($1)" &)
  for i in $(seq 1 50); do [ "$(sql -e "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE INFO LIKE 'DO SLEEP(0.005)%'")" = 1 ] && break; sleep 0.2; done
  log "監視手続きが待機中（CLI が移行ロックを取ったら 0.3 秒後に ID=$1 を KILL する）"; }

timed_kill(){ # CLI と同時に起動し、1.5 秒後に旧 writer の接続を KILL する
  (java -cp "$R/killer:$(cat $R/killer/cj.txt)" TimedKill $1 1500 | sed "s/^/  [KILL役] /" &)
  log "KILL 役を起動（1.5 秒後に ID=$1 を KILL）"; }

case "$1" in
setup)
  log "== 準備（手順書 §1: 旧 writer を閉じ、DB を保守停止にする）"
  sql -e "CREATE DATABASE IF NOT EXISTS verify_ops"
  sql verify_ops <<'SQL'
DROP PROCEDURE IF EXISTS kill_when_locked;
DELIMITER //
CREATE PROCEDURE kill_when_locked(target BIGINT)
BEGIN
  DECLARE n INT DEFAULT 0;
  WHILE IS_USED_LOCK('mannschaft_user_email_migration') IS NULL AND n < 6000 DO DO SLEEP(0.005); SET n = n + 1; END WHILE;
  DO SLEEP(0.3);
  KILL CONNECTION target;
END//
DELIMITER ;
SQL
  sql <<'SQL'
CREATE USER IF NOT EXISTS 'mail_writer'@'%' IDENTIFIED BY 'synthetic-mail-writer-password';
GRANT SELECT, INSERT, UPDATE, DELETE ON `mannschaft`.* TO 'mail_writer'@'%';
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'mannschaft'@'%';
GRANT SELECT ON `mannschaft`.* TO 'mannschaft'@'%';
ALTER USER 'mannschaft'@'%' ACCOUNT LOCK;
ALTER USER 'root'@'localhost' ACCOUNT LOCK;
SET GLOBAL event_scheduler = OFF;
SET GLOBAL offline_mode = ON;
SQL
  sql -e "SELECT CONCAT(User,'@',Host,' locked=',account_locked) FROM mysql.user ORDER BY User"
  sql -e "SHOW GRANTS FOR 'mannschaft'@'%'"
  log "$(state)"
  ;;
begin)
  log "== begin（DUAL への移行開始）"
  cli new begin mannschaft $OP 0 mannschaft % mail_writer %
  log "$(state)"
  sql -e "SET GLOBAL offline_mode = OFF"; log "offline_mode=OFF（両書き対応版を戻す想定。backfill は writer 稼働中に実行する）"
  ;;
live)
  log "== A: 旧 writer の生きた接続が残っている → 拒否されること（新コード）"
  open_old; cli new backfill mannschaft $OP 1 1; log "$(state)"; close_old ;;
killnew)
  log "== B: 判定中に旧 writer の接続が KILL される → 待って通ること（新コード）"
  open_old; timed_kill $OLD_ID; cli new backfill mannschaft $OP 1 1; log "$(state)"; close_old ;;
killold)
  log "== B': 同じ状況を修正前のコードで実行"
  open_old; timed_kill $OLD_ID; cli old backfill mannschaft $OP 1 1; log "$(state)"; close_old ;;
rejected)
  log "== C: ロック済み旧 writer のログイン拒否の直後に backfill（新コード）×${2:-5}"
  for n in $(seq 1 ${2:-5}); do
    docker run --rm --network host mysql:8.0 mysql -h127.0.0.1 -P33307 -umannschaft -pmannschaft -e "SELECT 1" 2>&1 | grep -o "Account is locked[^.]*" | head -1 | sed "s/^/  拒否: /"
    cli new backfill mannschaft $OP 1 1
  done; log "$(state)" ;;
esac
```

## 付録 B. KILL 役（TimedKill.java）

```java
import java.sql.*;
/** 起動から指定ミリ秒後に、指定 ID の接続を管理者として KILL する（実機検証用）。 */
public class TimedKill {
  public static void main(String[] a) throws Exception {
    long t0 = System.nanoTime();
    long target = Long.parseLong(a[0]), afterMs = Long.parseLong(a[1]);
    try (Connection c = DriverManager.getConnection("jdbc:mysql://127.0.0.1:33307/?sslMode=REQUIRED", "root", "root");
         Statement s = c.createStatement()) {
      long wait = afterMs - (System.nanoTime() - t0) / 1_000_000;
      if (wait > 0) Thread.sleep(wait);
      s.execute("KILL CONNECTION " + target);
      System.out.println("KILL " + target + " at +" + (System.nanoTime() - t0) / 1_000_000 + "ms");
    }
  }
}
```
