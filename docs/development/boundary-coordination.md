# 境界返済戦役の複数大名運用

親Issueは [#4022](https://github.com/kenta-0420/mannschaft/issues/4022)、仕様は[境界負債返済計画](../architecture/modular_monolith_boundary_debt_repayment.md)を正本とする。これは担当調整基盤の手順である。下記の裁可済みL0-M依存免除以外のPhase入口・子CMP起票・品質ゲートを維持する。

## 同じ文面を各セッションへ貼る指令正本

以下のコードブロック全体を、別セッションの大名へ同じまま貼る。領地を先に決める必要はない。領地取得はレーンreadyを意味しない。

```text
CMP-261021-0017 の複数大名として自領を運用してください。
最初に本陣のHEADを最新と仮定せず、git fetch origin main → git show origin/main:docs/development/boundary-coordination.md で最新正本を読む。本陣のpull/resetやdirty資産への更新は禁止。CLAUDE.md / AGENTS.mdも最新正本を読み、mannschaft-daimyo / role-assignment に従う。CLI/manifestが本陣に無ければ、--no-checkoutで新しい管理用worktreeを作り、scripts/manifest/guide/計画/規約だけsparse配置してCLIを実行する。全ファイルのcheckoutを標準にしない。管理用worktreeと足軽の実装用worktreeを分ける。
1. statusのclosed=trueなら親戦役終結済みとして着手せず終了する。最新origin/main、親Issue #4022の全コメント、台帳（docs/task-list.md の索引と docs/task-list/YYYY-MM.md の月別ファイル＋未畳み込みの申告 docs/task-list/changes/。実効台帳は node scripts/task-list-ledger.mjs render で見る。行の追加・更新は add / update の申告で行い、月別ファイルを直接編集しない）、移設先、調整CLIのstatusを確認する。本陣の既存資産は触らない。
2. statusで7領地の依頼・待ち・既存担当・入口を確認し、未所有で今進められる作業がある領地を選ぶ。working可能なレーンを優先し、無ければ読取準備で前提を整えられる領地を選ぶ。保持済みの領地しか無ければ担当を奪わず状況を報告する。
3. セッション固有UUIDv4を生成し、ownerを会話と引継書へ記録する。同じ本陣cwdでも他セッションとUUIDを共有しない。再開時のみ既存の自分のUUIDを使う。
4. CLI claim --territory <選んだ領地> --owner <UUID> がremoteに確定した後だけ、その領地の大名として足軽を運用する。競合・通信失敗・未確定なら足軽を起動しない。取得済み競合ではstatusを再読し、自分の取得が無いと確認した後に別の未所有領地で再試行する。通信失敗・結果不明では同じownerでstatusを読み、取得の成立有無を確定する。確認できない間は待機する。別領地を取るには現在の自領を明示解放する。
5. 次作業の選択前と待機からの再開前に必ずstatusを再取得し、他領地からの依頼・待ちを読む。自領内レーンでも既存holdを引き取らず、依存・手動gate・共有resourceを確認する。planningは読取準備のみ、workingは実装着手、preparation種別は証拠準備だけである。
6. 子CMPが未登録なら、専用worktreeのTask-Listのみの登録PRを先にmainへ通す。レーン/ロット・対象クラス・子CMP・branchを親Issueへ宣言する。波とGradle束を混同せず、後続波未確定を第1波の追加前提にしない。
7. 共有ファイル変更は指定ownerへ依頼し、依頼先/対象範囲/関連PR/必要な引渡し/状態をnoteへ追記する。L2の限定編集は本書のlimited-edit予約手順を使い、定数減を伴う場合は行削除もまとめてcount-decreaseとする。相手APIの既存ファイルを無断編集しない。自領内の足軽もクラス/ファイルごとに分け、同じファイルを並行編集させない。
8. 試練red→実装green→検分→必要な実機・アリシゼーション→CI→通常mergeを、既存の大名フローで行う。未実行をgreen扱いしない。main追従・push前更新とPRの最新状態確認を省かない。
9. レーン完了はmain着地PRとgreen検証を証拠にupdate doneする。保持中断はpaused/blockedでresourceを保持し、解放/引継ぎ前には足軽と共有編集を止める。既存担当の明示解放を確認せず引き取らない。TTLによる自動引取は禁止。
10. 関白当番は親Issueで宣言し、kanpakuの読取集計から依頼優先度・統合順・競合待ち・明示停止と移管を調整して集約報告する。第8領地や他領地の変更権限は持たず、不在でも各大名は通常どおり自走する。自領以外の作業を勝手に引き取らず、未解決依頼を残して引継書・親Issue・調整台帳へ記録する。PREや局所greenだけで親戦役を閉じない。Gradle撤退時だけ計画§14の判定・御裁可と代替出口証拠をgradle担当がgradle-withdrawn gateへ記録し、終結のL3-Bnn/I依存を読み替える。L5-Iは全入口・最新証拠・他レーン停止が必要。
```

## 古い本陣から開始する場合

本陣のHEADが古くdirtyな場合、本陣へpullやresetをせず、`git fetch origin main` の後に `git show origin/main:docs/development/boundary-coordination.md` で本手順を読む。CLIが本陣に無くても、本陣の作業木を更新する必要はない。

各大名はセッション固有の軽量な管理worktreeを標準とする。`git worktree add --detach --no-checkout <専用管理worktree> origin/main` で作成後、同worktreeで `git sparse-checkout set --no-cone` により `scripts/`、本manifest/guide、返済計画、`docs/task-list.md`・`docs/task-list/`（申告 `changes/` を含む）、README/CLAUDE/AGENTS/TEST_CONVENTION、rootの `.gitignore`、必要な `.claude/commands/` とスキルだけを配置する。`--no-checkout` を付けず全18,000超ファイルを先に展開すると、同じディスクを使う各セッションで空き容量を圧迫する。管理用worktreeは状態確認・調整操作だけに使い、実装足軽は規約どおり別の隔離worktreeを持つ。管理用worktreeの最新追従もdirty資産を保護し、作業再開時にmain上のCLI/manifestとの版一致を確認する。
## 配賦と所有

追跡する[manifest](boundary-coordination.json)が全141レーンの領地を一意に定める。

| 領地 | 担当 |
|---|---|
| foundation | L0-M/S/C、L1-G0/M/F/G |
| common-core | L1-K/A/R、L4の5領域とL4-I |
| repayment-a/b/c | L2の113発生元ロットを名前順round-robinで38/38/37に配賦 |
| gradle | L1-B、L3-0A/0K/0D/I/P/Bnn |
| closure | L-SHIME、L5-PRE-D/V/O、L5-I |

L2のA/B/Cは所有を分けるだけで、波やGradle束ではない。負債件数・D-3T件数を工数とみなさない。具体的L3-B01〜BnnはL3-0Aで固定し、個々の進捗は親Issueの既存チェックリストへ記録する。CLIのL3-Bnnは全束出口の予約枠で、planning→全束出口証拠後doneだけを受け付ける。束未確定の実装許可ではない。具体束を確定した後は、各Bの対象L2完了・依存DAG・パイロット継続判定を親Issueで確認して足軽へ渡し、個々Bの実装状態を同Issueへ記録する。aggregateのplanningは、個々Bを実装してよいという許可にも、入口充足後の個々Bを読取だけに制限する理由にも使わない。各Bのmodule内を実装し、共有buildへの反映時だけL3-Iをworkingへ進めて予約し、統合green後doneで解放する。全B出口が揃った時点でaggregateをdoneにする。

初期状態はL0-S/C・L1-K/G0だけを計画の完了記録としてseedする。L0-Mは9〜13計測予約・診断停止を含め担当保持、L1-Aは既存再開承認、L1-FはPR #4045の既存担当継続をlane単位のholdとする。common-core取得でもL1-Aを奪わず、L1-Rは付録Aの対象クラスと先行範囲を別途確認する。完了PRを観測したことと、担当が明示解放されたことを同一視しない。

## 関白の調整当番と読取集計

関白は第8領地ではなく、親Issue #4022で「関白当番 / セッション識別 / 担当期間 / 引継ぎ先または終了」を宣言する調整役である。7領地・全141レーン・L2の113ロットの配賦と所有は変えない。当番は依頼の優先度と統合順、共有資産の競合待ち、足軽の明示停止・解放・移管の合意を親Issueで調整し、各領地の進捗と残件を集約報告する。owner本人によるCLI操作と既存担当の明示解放を代行・省略せず、TTLや無応答を理由に担当を奪わない。当番不在・交代待ちでも、各大名は入口と予約を確認して通常どおり自走する。

```bash
node scripts/boundary-coordination.mjs kanpaku
```

`kanpaku` は全7領地の集計、blocked理由の依存先・担当別集約、領地・レーンのnote各系列の最終行、共有resourceの保持者、着手候補、L5-Iの終結入口と次に確認する `status --territory <領地>` コマンドをJSONで返す。台帳のreadと検証だけを行い、claim・update・commit・pushを行わない。ownerは不要で、関白専用のstate・領地・常駐daemonも作らない。noteの最終行は連絡の要約なので、未解決依頼の履歴は通常のstatusと親Issueで確認する。着手候補の表示は入口証拠の人による確認やclaimの代わりにはならず、集約を見て他領地を更新する権限も発生しない。

## 裁可済みL0-M依存免除

[2026-10-27の御裁可](https://github.com/kenta-0420/mannschaft/issues/4022#issuecomment-6430453220)「L0-Mは計測に時間がかかりすぎるためスキップ」により、L1-B→L0-Mの依存edgeだけを免除する。L0-Mは基準計測未完了・性能未実証のままで、既存の計測試行・rawを保持し、正式な基準計測成功やdoneへ読み替えない。L3-Pの比較baselineも未実証であり、後続の性能greenや§14のGradle全体撤退の裁可ではない。計画§5.1.1を参照する。

CLIのstatus APIと実CLIの全体status / `status --territory gradle` は `dependencyWaivers` に対象edge・裁可URL・理由・基準計測未完了情報を表示する。manifest/stateのschema・keys・digestは変えず、L0-Mのstate/hold/held/history/evidenceとfoundation所有者を変更しない。L1-Bのbuild/weights予約、owner境界、他依存・gate・L5終結排他を維持する。

再開前に最新origin/mainを取得し、この変更を含む新版CLIを管理worktreeへ配置する。旧CLIはL1-Bを保守的に拒否する。さらにL2のlimited-edit予約中は、既存heldのarchitecture・freeze-constantsを旧CLIが不正stateとして拒否し、statusを含む読取・更新ができない。全担当は予約開始前にmain上の新版CLIへ更新する。予約前や解放後まで旧CLIの全mutationが拒否されるとは扱わない。L0-Mのmeasurement予約とholdはこの裁可で解放されない。実際の計測中の同マシンheavy禁止と、L5終結前の停止・解放は別途既存ownerと調整する。

## 台帳の所在と初回だけの初期化

Node標準ライブラリとGitだけを使う。

```bash
node scripts/boundary-coordination.mjs status
```

実行状態はoriginの専用ブランチ `campaign/cmp-261021-0017-coordination` の `state.json`。mainとは親を持たないstate専用履歴であり、mainへマージしてはならない。mainへの通常実装PRとは別の調整台帳である。既存workflowのpush対象はmainのみなので、調整のたびに製品CIは起動しない。

本CLI・manifestをmainへ着地させた後、最初の管理担当だけが次を実行する。CLIはorigin/main上の両ファイルとの一致を確認する。既存refの再初期化・削除・force pushは禁止。

```bash
node scripts/boundary-coordination.mjs init
```

通常pushが通らない権限・保護設定なら、その理由を報告して停止する。資格情報を書き出したり別経路へ迂回したりしない。Gitの標準credential経路を使う。owner UUIDは共同作業者間の取り違え防止用であり、悪意ある同じGit書込権限者を隔離する認証秘密ではない。

CLIはGit objectだけを作成・取得し、作業木・index・HEAD・FETCH_HEADを変更しない。通常pushが更新する調整用remote-tracking refだけを許可し、それ以外のrefは変更しない。CAS競合では最新stateから操作を再評価する。push応答喪失時はcandidate commitがremote履歴に存在するか読戻して確定し、確認不能なら成功扱いしない。壊れたstate、manifest/schema不一致、通信失敗を空台帳へ丸めない。失敗後も同じownerでstatusを確認して再開する。manifestを将来改訂する場合、既存台帳と不一致なら停止するため、保持者全員の停止・明示移管を含む移行設計を別途行い、initで上書きしない。

## 日常操作

新規セッションでは次でUUIDを生成し、記録して使う。claimのowner省略時も新UUIDが発行され、失敗時も復旧できるようstderrへ先に表示する。

```bash
node -e "console.log(require('node:crypto').randomUUID())"
node scripts/boundary-coordination.mjs claim --territory common-core --owner <UUID>
node scripts/boundary-coordination.mjs update --lane L1-R --owner <UUID> --state planning --note '付録Aと既存先行担当を読取確認中'
node scripts/boundary-coordination.mjs update --gate return-targets --owner <UUID> --evidence '<親Issueの対象クラス宣言・既存担当との範囲調整>'
node scripts/boundary-coordination.mjs update --lane L1-R --owner <UUID> --state working
```

gateの条件・担当領地はmanifestに固定する。gate担当のownerだけが証拠つきで充足を記録できる。CLIは証拠の意味まで自動検証しないため、担当大名が入口条件に照合し、検分で裏取りする。gate設定だけで依存レーン完了やresourceを解放できない。

各L2ロットは `wave-<domain>` と `pattern-<domain>` gateを持つ。前者には登録済み波・子CMP・親Issueの証拠を、後者には採用パターンと追加入口（認可ならL1-A、C/FならL1-M）の充足証拠を記録する。後続波は先行波着手を妨げない。L3束割当/継続判定、L4入口/契約順、L5最新証拠もgateとして残し、未確定をready扱いしない。L3-IとL-SHIMEは常設のためdone後の再開を許し、各回の証拠をhistoryへ保持する。L3-0の基盤統合完了はIのdoneを証拠にbase-integrated gateへ固定し、後続P/Bの共有統合サイクルとは区別する。L4-Iの契約準備はplanningで行い、5領域の完了後にIのworking/全体統合へ進む。

noteは上書きせず追記する。依頼と応答はIDを揃え、未解決依頼を次の進捗で消さない。

```bash
node scripts/boundary-coordination.mjs update --territory repayment-a --owner <UUID> --note 'REQ-01 未解決: 宛先common-core / NameResolver API既存ファイル / PR #... / 必要な署名と移設先の引渡し待ち'
node scripts/boundary-coordination.mjs update --territory common-core --owner <UUID> --note 'REQ-01 応答: PR #...で提供 / 呼出側着手可 / 契約...'
```

statusの標準出力は7領地の概要・依頼note・hold・裁可済み依存免除を表示する。status --territory <自領> で自領レーン・gate条件/証拠・共有予約の詳細を確認する。claim/updateはowner・対象・新状態・commitの要点だけを表示する。各大名は作業選択・再開前に全領地のstatusを読む。自領内でもL1-R対象クラス・L2発生元・L3移設先をnoteへ記録し、他大名が確認できるようにする。通知daemonは持たない。親Issueの着手・中断・解放コメントも計画§7.3どおり続け、Git CAS台帳を排他確定の正本とする。食い違いがあれば着手せず、両方を確認して既存担当を保護する。

## 共有資産と待機・引継ぎ

| resource | 取得する段階・主なowner |
|---|---|
| build | L1-B/L1-M/L3-Iのworking開始。共有root build/settings/build-logic/CIは同時編集しない |
| architecture | L1-F/L1-G/L3-Iのworking開始。L2はlimited-editでfreeze-constantsと一括予約する限定範囲だけ。番人の判定・除外・検出は変更しない |
| freeze-constants | L1-F/L-SHIME。L2はlimited-editのcount-decreaseで証拠付きの実測定数減だけを許す |
| weights | L1-B/L3-I/L-SHIME。重み表の同時更新を防ぐ |
| verify-list | L1-G/L3-I/L4-I。L2は共有のverify必須化リストを編集するときだけ手動予約する |
| measurement | L0-Mの計測予約。計測窓と同マシンheavy停止は親Issueでも確認する |

計画§14で御裁可されたGradle撤退では、gradle担当のgradle-withdrawn gateに撤退判定・裁可・凍結空とModulith全verify等の代替出口証拠を記録する。この場合だけL5-IのL3-Bnn/I完了依存を読み替え、全L2/L4・最新最終証拠・他レーン停止は維持する。証拠なしの撤退や他領地のgate設定は認めない。

L5-Iは終結で使う共有resourceを取得し、その間の他レーンworkingを拒否する。L2のコード作業は別領地で並行でき、共有verifyリストを編集する段階だけ次を使う。下記のlimited-edit以外の既存番人の変更はそのownerへ依頼する。L2の同じ凍結ストアからの通常の別行削除は計画§7.4の照合・再生成手順を守り、並行可能でストア全体を独占しない。限定予約を通常の行削除すべての追加入口にはしない。

```bash
node scripts/boundary-coordination.mjs update --lane L2-actionmemo --owner <UUID> --resource verify-list --acquire
# 共有リストの変更と統合完了後に明示解放
node scripts/boundary-coordination.mjs update --lane L2-actionmemo --owner <UUID> --resource verify-list --free --confirmed-stopped --evidence '<共有変更PR・引渡し>'
```

### L2の限定編集予約

入口充足済みでworkingのL2レーンに限り、その領地のownerが `limited-edit` を予約できる。これは新しいresourceやmanifest項目ではなく、既存の `architecture` と `freeze-constants` を既存 `held` に一回のtransition/CASでまとめて取得する操作名である。どちらかが他レーン・既存holdに保持されていれば両方とも取得せず、stateは不変となる。manifest/stateのschema・keys・digest、7領地の配賦、依存・gate・L5終結排他は維持する。通常のL2 workingと別領地のコード作業は予約なしで並行できる。

| kind | 申告する限定範囲 |
|---|---|
| freeze-delete | 自ロットの返済内容と照合した凍結行の削除。通常の別行並行削除は予約不要だが、共有変更をまとめて統合する場合に使う |
| count-decrease | 同一返済に必須の凍結件数定数を実測へ引き下げる。`EXPECTED_LINES_*` に加え、完全一致型の `RawSqlTimeColumnGuardTest.EXPECTED_FROZEN_TIME_COLUMN_JAVA_BOUND` 等を含む。行削除を伴う場合も、このkindでまとめて申告する |
| regenerate | 最新mainを取り込んだツリーで、境界返済に直接伴うストア等の正規生成物を既定コマンドで再生成する。凍結ストアは絞り込みなしのarchUnitTestを使い、別予約の専有資産や他所管の生成物は既存手順に従う |

```bash
node scripts/boundary-coordination.mjs update --lane L2-actionmemo --owner <UUID> --resource limited-edit --acquire --kind freeze-delete --evidence 'PR #6448 / 対象ストアと削除行 / 自ロットの返済との照合'
# 定数減と行削除を同時に行う場合も、この1回の予約にまとめる
node scripts/boundary-coordination.mjs update --lane L2-actionmemo --owner <UUID> --resource limited-edit --acquire --kind count-decrease --before 50 --after 49 --measured 49 --evidence 'PR #6448 / 対象定数とストア / 実測49行・削除行の照合'
node scripts/boundary-coordination.mjs update --lane L2-actionmemo --owner <UUID> --resource limited-edit --acquire --kind regenerate --evidence 'PR #6448 / 境界返済に直接伴う正規生成物 / 最新main上の既定コマンド・他予約との非競合'
# 共有編集を止め、統合・引渡しの証拠を残して2資源を一括解放
node scripts/boundary-coordination.mjs update --lane L2-actionmemo --owner <UUID> --resource limited-edit --free --confirmed-stopped --evidence 'PR #6448 / 対象ストアと定数 / 編集停止・統合完了・引渡し'
```

上のacquire例は用途別の選択肢であり、一連の連続取得手順ではない。取得・解放の証拠はいずれも `PR #6448 / 対象 / 根拠` の形式とし、空・形式不足・未知kind・非L2・他owner・未着手/中断/done・未解消入口からの取得を認めない。count-decreaseは `before`・`after`・`measured` をすべて必須とし、非負整数で `after < before` かつ `after === measured` を満たす。0への減少は許すが、据置・増加・負数・小数・欠損は拒否する。他kindに定数変更を紛れ込ませない。

CLIは申告と排他を検査するだけで、PRの実差分、削除行と返済の対応、実測値の正しさを保証しない。担当者と独立検分者が最新mainへの追従、該当する既定コマンドでの正規再生成（凍結ストアは絞込なしの `./scripts/gradle-turnstile.sh ./gradlew archUnitTest`）、行数等の実測、減少行の全件照合と定数diff、対象の完全一致型番人を含む試験、必須CIのgreenとmain着地を確認し、PR本文と既定の履歴・証跡へ記録する。ArchUnit凍結の定数減は `archunit_freeze_history.md` へ記録する。独立検分と必須CIを予約取得の成功で代用しない。凍結行・定数の増加、番人の判定・除外・検出・formatter変更、UUID/`stored.rules`変更、全体refreeze・常時store creation・`--tests`絞込は、この予約で許可されない。build・weights・verify-list等の別予約は取得したことにならず、専有資産や他所管へ範囲を広げない。L-SHIMEの定期締め・推移報告・重み再生成は継続する。

limited-editの片方だけの取得・解放は認めない。paused/blockedでも2資源を保持し、gateでは解放されない。明示freeには停止確認と証拠が必要で、done・territory releaseでは両方解放し、territory handoffでは両方を次ownerへ維持して渡す。予約中のCLI互換性は上の更新手順に従い、古いCLIの読取失敗を台帳破損や再初期化の理由にしない。

resourceは `paused` / `blocked` にしても保持され、gate設定で解除されない。完了doneまたは明示releaseで解放する。territory handoffでは予約を次ownerへ引き継ぐ。重いGradle実行は引き続き既存turnstile経由とし、計測窓を避ける。resource予約をCPUロックや全面ファイルロックの代用にしない。

```bash
node scripts/boundary-coordination.mjs update --lane L1-R --owner <UUID> --state paused --note '担当保持。引継書...。未解決REQ-01...'
node scripts/boundary-coordination.mjs update --lane L1-R --owner <UUID> --state done --evidence '<main着地PR・green試験・出口照合>'
node scripts/boundary-coordination.mjs release --territory common-core --owner <UUID> --confirmed-stopped --evidence '<足軽停止・親Issue解放・引継書>'
node scripts/boundary-coordination.mjs handoff --territory common-core --owner <旧UUID> --to <新UUID> --confirmed-stopped --evidence '<親Issue合意・足軽停止・引継書>'
```

既存lane holdだけの移管は、当該既存担当の明示解放・足軽停止を親Issueで確認した後、領地取得済みownerが行う。期限経過やPRが完了らしいという理由だけでは実行しない。外部担当へ連絡不能なままの自動引取は行わない。

```bash
node scripts/boundary-coordination.mjs handoff --lane L1-A --owner <自UUID> --from existing:L1-A --to <自UUID> --confirmed-stopped --evidence '<既存担当の明示解放コメントURL・引継書>'
```

### 旧ownerと連絡不能な場合の例外移管

CMP-261231-2233 の例外手順は foundation・repayment-a・repayment-b・closure に適用する。旧ownerが応答可能なら、停止・保全・合意を確認して本人から通常の `handoff` を行う。

1. 管理担当は、旧ownerへの連絡結果、旧セッション・足軽・ジョブ・共有編集の停止または隔離、未コミット・未追跡資産と計測原本・引継書の保全、受け手本人とUUIDの対応を確認する。証跡は親Issue #4022 のコメントに記録する。機密の原本は所定の保全先に留め、Issue には参照と確認結果だけを残す。
2. リポジトリ管理者は、確認済み証跡を参照する個別裁可を親Issue #4022 に新規コメントする。本文は下のJSONブロックのみとし、`head` は正規 `status` の調整枝先端、`from` と `to` は実際の旧・新owner UUIDv4、4つの証跡は親Issueコメント ID の文字列に置き換える。状態・証跡・対象が変わった場合は、確認をやり直して新規裁可を発行する。

```json
{
  "kind": "boundary-recovery/v1",
  "campaign": "CMP-261021-0017",
  "territory": "foundation",
  "from": "<旧owner UUIDv4>",
  "to": "<新owner UUIDv4>",
  "head": "<statusで得た調整枝先端の40桁SHA>",
  "unreachable": "<連絡不能を確認したコメントID>",
  "isolation": "<停止または隔離を確認したコメントID>",
  "preservation": "<資産保全を確認したコメントID>",
  "recipient": "<受け手本人とUUIDを確認したコメントID>"
}
```

3. 実行するリポジトリ管理者は、公式HTTPS originと、本人の認証済み `gh` を使い、main採用済みのCLIで実行する。

```bash
node scripts/boundary-coordination.mjs recover --territory foundation --from <旧UUID> --to <新UUID> --approval <裁可コメントID>
```

CLI は GitHub API で実行者・裁可者の管理権限と、親Issueの未編集の裁可および裁可時点までの証跡を確認する。証拠の内容と実際の停止・保全は手順1の管理担当が検証する。裁可の対象と現在の調整枝先端が一致するときだけ、通常pushで一度だけ適用する。競合や裁可の再利用は停止し、送信応答を失った場合は候補commitの到達性と新ownerを確認する。

対象領地の owner を更新し、同領地の `working` は `paused` にする。既存hold・予約・履歴、他領地とゲートは維持する。裁可者・実行者・裁可コメント・旧新UUID・対象headと証跡を領地noteに記録する。新owner本人は `status --territory <領地>` で owner と共有予約を読み戻し、定期実行の接続・認証と自領の着手条件を確認する。

## 検証と受け入れ条件

`node --test scripts/boundary-coordination.test.mjs` がAC1〜9の根拠である。ローカルbareを使う実Git競合、異なる領地の再試行、応答喪失/送信失敗、担当保持、UUID/移管、入口/gate、共有resource、L2並行、L5終結排他、依頼追記、dirty作業木/index/調整用追跡ref以外のref不変を検証する。PR軽量検査（`.github/workflows/pr-light-checks.yml` の `[Harness]` step。旧Harness CI）でも同じ試験を実行する。

例外移管の試験は GitHub API 応答を検体化し、書き込みは隔離した実Git台帳に限定する。個別裁可による移管と予約・履歴の維持、権限不足・証跡不備・裁可対象の相違の拒否、競合時の停止、送信前と送信後の障害の区別を確認する。

L0-M依存免除の追加試験は `計測免除AC1/2`（L1-B着手・完了、L0-Mと他lane不変、schema/keys/digest不変）、`計測免除AC3` の2本（build/weights・owner・L5排他、L1-G/L2入口・measurement停止条件）、`計測免除AC4`（status APIと実CLI全体/gradleの裁可表示）の4本。既存のL1-M未解消依存試験も維持し、CAS・通信失敗・dirty資産保全試験を削除しない。

関白・限定編集の追加ACは次のとおり。対応テストのgreenと実施範囲を確認して完了判定する。

| AC | 確認内容 |
|---|---|
| 関白 | kanpakuが全7領地・依存先/担当別blocked・note各系列最終行・共有保持・着手候補・L5入口・次コマンドを集約し、owner不要でcommit/push・state変更を行わない。依頼や候補が0件でも読める |
| 継続性 | 7領地・全配賦、manifest/stateのschema・keys・digest・既存hold/history/evidenceを維持し、関白不在でも通常操作できる |
| 取得境界 | L2 working owner・充足入口・有効kind・PR/対象/根拠付き証拠だけを受け付け、他owner・非L2・空/不正値・L5終結中を拒否する |
| 数値境界 | count-decreaseの3数値必須、非負整数・after<before・after=measuredを確認し、0への減少を許し、据置/増加/負数/小数/欠損を拒否する |
| 排他と途中失敗 | 2資源を原子的に取得・解放し、片方競合・CAS再試行・通信失敗で部分取得や成功の誤認がない。通常L2並行・既存L1-F hold・他共有予約・L5排他を維持する |
| 停止と移管 | paused/blockedは両方保持、freeは停止証拠必須、done/releaseは両方解放、handoffは両方維持する。片方だけの不正heldを拒否する |
| 実差分と性能 | CLIが実差分を保証しないことを明示し、照合・境界返済に直接伴う正規再生成・完全一致型を含む実測定数減・履歴・独立検分・必須CIのgreenを確認し、別予約の専有資産や他所管を侵さない。kanpakuは既存の1回の台帳readから集計し、daemonや反復取得を追加しない |

実行結果・AC対応・5類型・実origin未実施の範囲は[検証記録](../evidence/CMP-261022-1026-coordination.md)を参照する。

本変更は製品UI/API/DBを変更しないため、画面E2Eと権限ロール横断・画面探索は対象外。代わりにmain着地後、実originで初期化→claim→status→releaseを管理担当が行い、remote台帳と保持3件を読戻して確認する。実origin未検証をローカル試験のgreenで代用しない。
