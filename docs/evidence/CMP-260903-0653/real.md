# CMP-260903-0653 本人希望・交代申請履歴の実機

2026-12-30 JST、固定 `1181398b169991e1c1656673b615b32f1a21799b`（実装 PR #6038 の採用内容を含む）の実 BE・FE・MySQL・Valkey・Chromium で正常実機が成功した。対象 spec は `frontend/tests/e2e/real/cmp0653-real.spec.ts`、設定は `frontend/playwright-cmp0653.config.ts`。結果は **1 passed (1.7m)、exit 0**。[実行原票](real-result.txt)、[観測](real-observations.json)、[試験ソース SHA-256](real-test-sha256.txt) を残した。

追加した spec/config だけの ESLint も exit 0、指摘0件だった。全量テストを追加実行したものではない。

## 専用環境と開放条件

- BE `http://localhost:18083`、FE `http://localhost:13083`。起動前に Windows・WSL の両側で BE/FE/DB/Valkey の候補ポートに listener が無いことを確認した。本陣8080/3000、生成用8082、共有3306/6379は使っていない。
- `verification-run.mjs` が clean worktree の上記 SHA をそれぞれ archive 展開し、BE は `gradle-turnstile.sh` 経由の `bootRun --no-daemon`、FE は `npm ci` 後の Nuxt dev で起動した。追跡外の追加 spec/config だけを FE scratch へ持ち込んだ。製品コードの差し替えはしていない。
- [health と PID 世代](real-health.json): BE PID `2286687` / start `56427688` / scratch `run-Vf5V8r`、FE PID `2284517` / start `56380654` / scratch `run-GhoPzn` を各 runner と照合。BE health、DB、Redis、readiness は UP、FE は HTML / HTTP 200。画面の API 通信先が専用 BE の origin だけであることも spec で検証した。
- DB `cmp0653_real_261230`、MySQL `cmp0653-real-261230-mysql:13383`、Valkey `cmp0653-real-261230-valkey:16383`。[所有ラベル・世代](real-owned-containers.txt) を採取した。DB と暗号鍵・検索鍵は新規の専用セットで、既存利用者 DB と本陣 local 設定は使用していない。プロファイルは `ci` と専用の外部設定、メールは模擬送信である。
- シフトは先行リリースの既定閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED=false` の対象である。本実機は**専用環境の開放プロファイル**で行った。チームに所属しない運営専用の合成利用者が、既存の正規管理 API `PUT /api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED` で必要時間だけ true にした。運営用の fixture role 作成は既存 seed 金型に従い、チーム ADMIN・本人とは別 ID とした。認可・サービスの既定値は変更していない。

## 対象操作と結果

API 補助はログイン、前提の作成・状態変更、後始末に用いた。履歴表示そのものは全件、実ブラウザで `/my` を開き、本人履歴へのリンクをクリックして確認した。公開取消は既存の合法な `PUBLISHED → ADJUSTING` を前提操作として使い、禁止されている DRAFT への逆行は作っていない。

| 観点 | 画面操作と実応答 | 結果 |
| --- | --- | --- |
| 本人の正常履歴 | `/my` の本人履歴入口から `/my/shifts` へ移動。希望・交代の両 GET が200。希望 ID 1 のメモと交代 ID 1 の理由を別セクションで表示 | 成功 |
| 公開取消後の保持 | 合法な公開取消後、再び `/my` から入口をクリック。同じ希望・交代 ID と内容を表示し、両 GET が200 | 成功 |
| 親の割当保護 | 調整中の親の画面で「割当は非公開」。画面が取得した実 slots 応答は `assignmentMasked=true`、`assignedUserIds=[]` | 成功 |
| 同チームの別本人 | 別の MEMBER セッションで同じ入口をクリック。希望・交代の両方が空表示で、元本人のカードは0件 | 成功 |
| 他テナント | 別チームの本人セッションで同じ入口をクリック。希望・交代の両方が空表示で、元本人のカードは0件 | 成功 |
| 未公開 DRAFT 親 | 履歴を閲覧した MEMBER が通常の詳細 URL を開いても実 API は404。「お探しの情報を表示できませんでした」を表示し、親タイトルを表示しない | 成功 |

本人以外の履歴を選ぶ URL やパラメーターを追加していない。本人履歴に親詳細・他人割当の閲覧資格を足していない。過去相当 DRAFT・削除親・null・障害・全状態 matrix・SQL 本数の既存契約試験を、この実機1本で再実施したとは主張しない。

## 画像確認

1280×900 / ja-JP の6枚を実際に視覚確認した。[公開取消後の本人履歴](assets/unpublished-history.png)、[割当非公開](assets/unpublished-assignment-masked.png)、[同チーム別人の空表示](assets/peer-empty.png)、[DRAFT 親の拒否](assets/draft-parent-denied.png) に期待した本文を確認した。[公開中](assets/published-history.png) と [他テナント](assets/other-tenant-empty.png) の撮影には遷移スピナーが一時的に残っており、これら2枚を表示安定性の合格根拠には使わない。履歴カードの表示・非表示と実応答は spec の assertion で確認した。独立した探索・視覚検査は別工程で行う。

## 前提失敗と後始末

最初の2回は UI 前に停止した。初回は試験データの不正なチーム公開区分（PRIVATE）を、既存金型の有効値 PUBLIC へ修正した。2回目は新規 DB の既定閉鎖403を確認したため、上記の正規管理設定による専用開放を前提に加えた。[初回原票](preparation-attempt1.txt)、[2回目原票](preparation-attempt2.txt) と各 cleanup を保存し、成功した実機と区別する。これらを製品不具合や回帰 red の証拠とは扱わない。

成功実機の [cleanup](real-cleanup.json) は3 BrowserContext の閉鎖、合成利用者・シフト表・ポジション・チームの後始末 `failures=[]`、フラグ `false → true → false` の正規 API 復元を記録している。fixture の運営 role 行も ID・利用者・role・無所属条件の完全一致で削除した。

BE・FE・専用コンテナは、Root が承認した CMP-260903-0657 の同固定 source による順序共用のため同じ担当が保持中である。[runner 記録](real-runtime-receipts.json) の保持状態を成功 cleanup と混同しない。0653 の探索後は自身の fixture とフラグを復元して受け渡した。[受渡し原票](runtime-handoff-0657.json) に source・所有 PID 世代・health・専用DB・2flag の元値 false を再照合した結果を記録した。後続検証の環境解放後に所有 PID 世代・container ID/label を照合して停止・撤去し、runner の `cleanup=removed` と専用 listener の消滅を別途記録する。保持の再確認は2026-12-30 05:15 UTC、担当は `own_history_real_followup_261230`。共有環境は停止・再作成していない。
