# B0 Phase 3B runner

## CMP-261108-2026 f588 3住民の部分観測候補（2026-11-12）

累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` は旧64 persona / 64 journey / 120 insight の全fieldとトップrunId/environmentを保持し、3/3/3を追加して67/67/123とする。元run `ranchmapping-f58861cdcb86324354bcd246` とsource `f0b37dc6f723b33cc4364143d8230f228b3d6792` を個別宣言に保持し、H9へ書き換えない。原journey IDは各 `sourceJourneyId` に保持し、累積一意IDと原reportにないinsight IDは登録時付与。選択証拠は `docs/evidence/CMP-261108-2026/f588-resident-observations.json` とroot確認済み3枚の原bytes画像。観測は `actual-resident-artifacts` / `trusted=false` / `observed-unverified` / `coveragePassed=false` で、探索全体のPASSや戦役完了を示さない。

一般住民の確定後「準備中」はsource修正済みだが新artifactの実機再検証待ち。中断住民は2回答の保存復帰を確認し、環境終了で診断完了未到達。スマホ住民は出生結果を390×844・360×800で、64タイプ診断結果の上部を360×800で確認し、画面外の本文は未確認。3住民とも入口を探したが、widget初期OFFは既存opt-in仕様であり導線不在の確定不具合とはしない。native radio 20pxだけでは不備とせずlabel有効範囲は未測定。親/UI host exit1と未完を維持する。

通常generatorは候補overlayを `.b0-local` から読みexit0、現台帳の694 campaignを含む全量生成版を採択候補とする。累積正本・local copy・生成overlayはdeepEqual、旧64/64/120と旧run環境を全field保持。生成データ全体では `b0RunOverlay`、`campaigns`、`generatedAt`、`sourceCounts`、`sources`、`verification` が更新された。旧680 campaignに固定したoverlay差替え版は現台帳を14件欠落しL37 CMP行数不一致となるため棄却。採択候補の通常validatorと `--self-test-overlay` は各exit1、既存GitHub snapshot参照集合不一致（L46）で停止する。overlay宣言を既存validatorから限定抽出した検査と10不正例拒否は別判定であり、通常validator合格ではない。静的ボードUIはroot実見で受入済み。`docs/evidence/CMP-261108-2026/f588-board-ui-proof.json` に初回/再読込123件・旧120投影保持・新3の出所保存・重複0、3カード/各drawer、撤収stageを記録した。sourceHeadは保存値でexact、専用UI欄はない。先行v1の遷移途中PNGは採用せず外部原本を保持し、製品不具合には数えない。この確認は静的ボードのみであり、新H9実機・独立探索・coverage・正式完了・task-list更新は未実施。

## CMP-261107-0551 正式3住民の観測追記準備（2026-11-08）

累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` の旧58/58/114全fieldとトップrunId/environmentを保持し、実住民3 persona/3 journey/4 insightだけ追記して61/61/118とした。元runは `ranch64-3fe7b1454ec1c5086db2c581`、個別sourceHeadは `4ce3aa26785871ee363c90b0a514f023ca20723a`。persona/journey IDは原reportの一意IDを維持し、固定P01–P20へ変換しない。選択証拠は `docs/evidence/CMP-261107-0551/resident-observations-20261108.json`。3人全目的達成・正式探索実施完了のroot採択と、4観測の `actual-resident-artifacts` / `trusted=false` / `observed-unverified` / coverage=falseを分ける。

小領域は実寸観測有効だが今回未変更component。mobile touch直後の素材準備中は原PNGを残し、root再試行では持続欠落非再現・元直接原因UNKNOWNとする。裁定は同directoryの `resident-root-disposition.md`。新確定bug0であり、未実証観測を修復済みへ昇格しない。

ignored `.b0-local/run-cmp0551-observations-20261108.json` を正本同一copyとし、通常generatorはsparse spec未配置の初回失敗を保持後、frontend/tests展開で正規実行成功。無関係global同期diffを採用せずbaselineのb0RunOverlayだけを生成overlayへ置換し、overlay外deepEqual・正本/copy/通常生成/採用overlay deepEqualを確認した。通常validator/自己検証全体は既知snapshot参照集合不一致FAIL、baseline保持の限定出力は既存CMP行数不一致FAIL。overlay限定宣言検査と不正10例拒否の合格は全体合格ではない。静的ボードUIはroot GO下で初回118/reload118・全行deepEqual・重複0、旧114投影保持/新4を確認。現HTMLのnew4 runId/originalRunId/sourceHead保存はexact、旧版のトップrunId保存制限は今回へ持ち込まない。カードpersona/journey/evidence/登録元とdrawer元runの表示を確認し、sourceHead専用UI欄なしは保存検証と分ける。board-ui-safe.jsonに12.223秒・所有資源0を記録し、先行2失敗も保持。実装PR #4353の新CI/build/mergeと正式完了JSON・task-list更新は別ゲートであり、この追記時点はIN_PROGRESS。

既存の `beta-inventory-board-b0-coverage.json` をspecの唯一の正本として、journey単位でPlaywrightを実行します。

```powershell
node docs/prototypes/run-b0-alicization.mjs list
node docs/prototypes/run-b0-alicization.mjs dry-run B0-J7
$env:BASE_URL='http://localhost:3001'; $env:API_BASE_URL='http://localhost:8081'; $env:B0_REAL_DB='true'
$env:TEST_ADMIN_EMAIL='...'; $env:TEST_ADMIN_PASSWORD='...'
$env:TEST_USER_EMAIL='...'; $env:TEST_USER_PASSWORD='...'
$env:TEST_USER2_EMAIL='...'; $env:TEST_USER2_PASSWORD='...'
$env:B0_THREE_BROWSER_CONTEXTS='true'
node docs/prototypes/run-b0-alicization.mjs run B0-J7
```

実行には実UI・実DBと3利用者の認証条件が必要です。未充足時は`blocked`を記録して非0終了します。結果と証拠は`docs/prototypes/.b0-local/`へ保存し、認証情報は保存しません。

## 気づき箱への連携

気づきの**状態**（未整理・課題化済・修正中・対応済）の正本は `docs/prototypes/insight-status.js` です（PR で更新）。ボードはこのファイルをIndexedDBの状態より優先して表示します。ボード上で動かした状態はそのブラウザにだけ保存されるため、ヘッダの「状態を書き出す」で `insight-status.js` を生成し、差し替えて PR に含めます。書式の検証は `node docs/prototypes/validate-beta-inventory-board.mjs [--insight-status <path>]` が行います。

Playwright specから気づきを残す場合は、`inventory-insight` annotationの`description`へJSONを設定します。

```ts
test.info().annotations.push({
  type: 'inventory-insight',
  description: JSON.stringify({
    id: 'B0-J3-P06-001',
    featureKey: 'village-events-attendance-response',
    featureDetail: '出欠回答',
    personaId: 'P06',
    urgency: 'urgent',
    priority: 'should',
    title: '回答後の次の操作が分からない',
    detail: '回答保存後も画面の変化が小さく、完了したか判断できない',
    page: '/teams/demo/schedules/123',
    screenshotPath: 'test-results/B0-J3-P06-001.png'
  })
});
```

`featureDetail`は任意の文字列です。`urgency`は`urgent`（急ぎ）、`normal`（通常）、`when-free`（空いた時）から指定し、省略時は`normal`になります。

`personaId`は計画に定義した`P01`〜`P20`だけを許可します。省略時は「統括／ペルソナ未特定」です。テスト失敗も統括による気づきとして記録されます。

既存runnerを使わない住民の逐次探索も、実証跡の構造化登録として既存overlayへ取り込めます。この場合は`registrationSource: actual-resident-artifacts`、`trusted: false`、`status: observed-unverified`を明示し、`personas`と`journeys`に一意の実ID・personaArchetype・元runId・sourceHead・evidencePath・目的を宣言します。気づきはその宣言に対応するpersonaId/journeyId・originalRunId・証拠を保持します。原本にIDが無い場合は登録時付与と明記し、固定P01〜P20へ偽って変換しません。既存runner/dynamic runnerの実行やcoverage合格を意味しません。`node docs/prototypes/validate-beta-inventory-board.mjs --self-test-overlay`で宣言整合と不正なID・証拠欠落の拒否を確認できます。

累積overlayの`environment.sourceHead`は登録時の環境基準です。個々の実行headとrunIdは各persona/journey宣言に保持し、異なるhead・runの観測を同じ値へ書き換えません。各journeyのsourceHead/runIdは対応するpersonaと一致し、insightのoriginalRunIdは対応journeyのrunIdと一致する必要があります。自己検証は異なる2head・2runの正規受理と、persona/journey間のhead不一致・insightの元run不一致の拒否も確認します。

### 台帳と気づき箱を同期する

共有する観測は [累積正本](../evidence/CMP-261015-1510/resident-overlay.json) へ登録する。生成済みの JavaScript だけに追記すると次回の生成で消える。実効台帳の変更後はリポジトリのルートで次を順に実行し、失敗したらその時点で停止する。最初のコマンドは GitHub への読み取り権限が必要。同期時刻以降に台帳の行や参照が増えたら、最新の main に追随してからやり直す。

```powershell
Remove-Item Env:B0_INCLUDE_LOCAL_OVERLAY -ErrorAction SilentlyContinue
python docs/prototypes/sync-beta-inventory-github.py --repo Mannschaft2026/mannschaft
if ($LASTEXITCODE -ne 0) { throw "GitHub 参照の同期に失敗しました" }
python docs/prototypes/generate-beta-inventory-board-data.py
if ($LASTEXITCODE -ne 0) { throw "データ生成に失敗しました" }
node docs/prototypes/validate-beta-inventory-board.mjs --self-test-overlay
if ($LASTEXITCODE -ne 0) { throw "全体検査に失敗しました" }
python -m unittest discover -s docs/prototypes -p 'test_board_generation.py'
if ($LASTEXITCODE -ne 0) { throw "回帰試験に失敗しました" }
```

機能の追加時は機能台帳と同じキーで `beta-inventory-board-decisions.json` の分類と根拠も更新する。利用者が未承認の判断は提案として扱う。

### ローカルの結果だけを確認する場合

以下は最新のローカル結果を優先する。確認後は上記の通常生成に戻し、ローカル限定の観測を共有用の差分に含めない。

```powershell
$env:B0_INCLUDE_LOCAL_OVERLAY='true'
python docs/prototypes/generate-beta-inventory-board-data.py
```

再生成された画面を開くと、`b0RunOverlay.insights`が既存のIndexedDBへ重複なしで取り込まれます。取り込み後の状態（対応済など）は `insight-status.js` に元ID（例: `ALIC-CMP0035-B-YA-01`）をキーに記録し、ボードの「状態を書き出す」で更新します。手入力と自動探索は同じ「気づき箱」に並び、登録元・persona・journey・runId・証拠パスを保持します。

第二陣時点の累積登録（履歴）は `docs/evidence/CMP-261015-1510/resident-overlay.json` の6 persona / 6 journey / 13 insight。第一陣 `CMP-261022-0338/resident-overlay.json` の3/3/5は全フィールドを保持し、第二陣c717の3/3/8を追記しています。再生成する際はこの正本を `docs/prototypes/.b0-local/run-october-wave2-20261026.json` へコピーし、他のrunが最新mtimeで選択されないことを確認してから上記生成を実行します。生成後は正本・ignored copy・`b0RunOverlay` の構造一致、通常validator、`--self-test-overlay` を確認します。新8件の住民画像はprivate原本へのpath参照だけで、画像実体は含めません。

2026-10-27の交代相談I03登録後は同正本に21 persona / 21 journey / 48 insightを累積する。直前の18/18/42は全フィールド保持し、3/3/6のみ追加した。今回のrun・配役の正本はprivate `resident-purpose-contract.json`、公開出所は `docs/evidence/CMP-261010-1432/resident-observations-20261027.json`。再生成用copyは `docs/prototypes/.b0-local/run-cmp1432a-observations-20261027.json`。3住民全員で探索実施完了と目的未達を分離する。通常validatorと自己検証全体は既存GitHub snapshot参照集合不一致で失敗しており、overlay限定検査の合格と混同しない。

0649第三固定追試後の新D観測は `docs/evidence/CMP-261021-0649/proofs/third-D-observations.json` を出所に、同累積正本へ1 persona / 1 journey / 1 insightだけ追加した。旧21/21/48の全フィールドと旧run/sourceを保持して22/22/49とする。新sourceは84c8、runはevidence-standard-fixed-84c8-03、ownerはcmp1432f-e48ca45535。独立Dは実施完了true/全目的false、相談状態・担当名・相談個別切替の未達を保持し、trusted=false/observed-unverified/coverage不昇格。原本にない一意IDは登録時付与で固定P01-P20へ変換しない。再生成用copyは専用WT内の `.b0-local/run-cmp0649-third-observations-20261028.json`。通常snapshot validatorの既知参照集合不一致とボードUI未検証を、overlay限定検査の成功へ読み替えない。

2026-10-28の第五陣fresh3登録後は同正本に25 persona / 25 journey / 54 insightを累積する。直前22/22/49の全フィールドを保持し、fresh3のみ3/3/5を追加。公開選択証拠は `docs/evidence/october-fresh3-20261028/resident-observations.json`、root制御再現は別の `root-name-only-proof.json`。3住民とも1 context生成/閉鎖、予期しない業務書込0・pageErrors0・runtime不変で探索実施完了だが、全目的達成ではない。fresh1/fresh2を転用せず、recovery-build5のsource head一致とoutput全bytes同一を区別する。再生成用copyは `docs/prototypes/.b0-local/run-october-fresh3-20261028.json`。最新mtime選択を確認し、正本/copy/生成overlay構造一致と通常validator・自己検証を行う。NAME_ONLY詳細不備はroot再現のみを根拠に別CMP-261028-0513へ未着手登録し、住民insightの未実証ラベルを変更しない。

2026-10-28の委員会目的・高齢住民の追加探索は `docs/evidence/CMP-261027-1311/additional-observations.json` を選択証拠として、累積正本へ1 persona / 1 journey / 1 insightだけ追記する。旧25/25/54の全フィールドをdeep保持し26/26/55とする。旧fresh3の3住民＋追加1のB0合計4住民と、委員会目的の一般・ADHD・高齢の3住民、メールキュー目的1住民を区別する。追加住民は一覧/詳細へ到達、活動・伝達履歴・帰還は未達。途中で目的組織名だけ補足し、不可視項目混在とlocator Timeout制約を保持する。探索実施完了true・全目的false・coveragefalse・observed-unverifiedを維持し、旧fresh3全目的falseを書き換えない。FE8f/BE1aのsame-head recovery-build5で、output全byte同一は主張しない。再生成用copyは `.b0-local/run-committee-third-resident-20261028.json`。探索stageはroot裁定で実施・観測triage・正常閉鎖を受入済みであり、全目的達成やB0 coverage合格とは区別する。

2026-10-28のアリシゼーション run-20261028（戦役 CMP-260827-1152）の住民4体は、公開選択観測 `docs/evidence/CMP-260827-1152/resident-observations.json` を出所に、同累積正本へ4 persona / 4 journey / 19 insightだけ追記する。旧26/26/55の全フィールドを保持して30/30/74とする。runIdは `alicization-cmp1152-run-20261028`、sourceHeadは `dae9f24a922cd9b06d87e4ec4d46e4f55ab65004`（`d3e0d74f2d` + 実機spec 1件）。住民は一般×中断・放棄（チームADMIN）、一般×隙間狙い（部外者）、スマホ片手×表示崩れ（MEMBER）、一般×連打（SYSTEM_ADMIN）。registrationSource=actual-resident-artifacts・trusted=false・observed-unverifiedを維持し、確定不具合2件（CMP-261028-2328・CMP-261028-2329）も住民insight側は未実証ラベルのままとする。画像実体は含めず、private原本 `.claude/worktrees/agent-a7d0f0151e64065b2/frontend/test-results/alicization/run-20261028/resident{1..4}/` へのpath参照のみ。再生成用copyは `.b0-local/run-alicization-cmp1152-20261028.json`。通常validatorは既知のGitHub snapshot参照集合不一致で失敗しており、overlay限定検査（`validateRunOverlay` と `--self-test-overlay` ブロックの抜き出し実行）の合格と混同しない。

2026-10-29 CMP-261004-1819の3住民を同累積正本へ3 persona / 3 journey / 3 insight追記。旧33/33/75全フィールドをdeep保持し36/36/78。公開選択要約は `docs/evidence/CMP-261004-1819/resident-observations.json`、actor/runIdを保持、journeyIdのみ登録時付与。実FE8fe/BE304を分離し、1達成2部分・画像評価なし・未実証・coverage不昇格を保持。通常validator全体とoverlay限定検査を区別する。

### CMP-260908-2116 run08 の観測追加（2026-10-29）

通常generatorの出力はprivate比較証拠へSHA付きで保持した。今回の目的は観測反映だけであり、最新task-listに由来する無関係なcampaign派生同期は含めないというroot裁定により、生成JSはbaselineの全fieldを保持してb0RunOverlayだけを正本へ置換した。outside-overlay baseline deepEqualとoverlay正本deepEqualを限定確認し、通常global validatorの既存GitHubスナップショット不整合FAILは保持する。実UIは既存decisionのB4で新4件と登録元・元run・sourceを確認し、reloadの既存autoloadによる再取込後も4件で非重複だった。新ブラウザは専有context・profileだけを閉鎖した。cleanupは完了したが実74.024秒で予定reserve60秒を超過したため、上限遵守は主張しない（全経過102.758秒）。

A/B/D各1 persona・journeyと4件の未検証観測を累積正本へ追加した。元run: CMP-260908-2116-revalidation-20261029-08、sourceHead: ac49b5af784b79bade786ac0c82b9bb3822289f3。標準run exit1・finish未作成・全goalsReached=false・終了目標時刻（closeby）超過を保持し、固定試験の合格で探索の未達を置き換えない。出所・選別観測・root裏取りは docs/evidence/CMP-260908-2116/proofs/resident-observations.json に記録した。actual-resident-artifacts / trusted=false / observed-unverified として登録し、B0coverage・製品修正完了を主張しない。既存トップrunIdと旧値を保持し、ignored .b0-local/run-cmp2116-observations-20261029.json を正本copyとして通常generatorへ渡す。

### CMP-260910-1555 run11 の観測追加（2026-10-30）

A/B/Cの独立3 persona・3 journey・3 insightを、元run `CMP-260910-1555-revalidation-20261030-11`・source `588407f98b2b7aecd99897c26bdd3b6129768a82` のまま累積正本へ追加した。旧36/36/79の全フィールド/元run/head/トップrunIdを保持し39/39/82とする。選別出所は `docs/evidence/CMP-260910-1555/resident-observations-20261030.json`。A/C目的達成、B目的未達と探索実施完了を分離し、actual-resident-artifacts / trusted=false / observed-unverified / coverage=false / 親1555未完了を維持する。固定58件中57pass・必須全greenでもoptional deputy menu未達や住民観測を昇格させない。

生成JSは最新main baselineを保持しb0RunOverlayだけを正本へ置換する。ignored `.b0-local/run-cmp1555-observations-20261030.json` は再生成可能な正本同一copyだけとし、最新mtime選択・全構造一致・overlay外deepEqualを検証する。通常validatorの既存GitHub snapshot不整合FAILとoverlay限定checkを分離する。ボード実UIは既存autoloadの初回82件→reload後82件・全行deepEqualで、新3cardと旧79件のimport投影字段保持を確認した（原本全fields保持は別構造検査）。検証後のworktree切替/sparse後にprivate helper原本が不在となり、消失時点/完全再現性は未確認。事故は正常cleanup/削除許可とは扱わず、元safe/画像識別子SHAと制限を選別観測へ保持した。

専有Windows Playwright/Chromiumでボード取込・再読込を実測し、選別画像1枚をrootが実視認した。証拠はprivate artifact `cmp1555-board-ui-3326722d4d91/board-ui-safe.json`（SHA256 `8dafb9f0e92e15b1117290bb31f3cf26297be77426bbc8640b7f6c283a55a1cf`）。全経過28.230秒、撤収18.874秒で固定作業180秒・撤収120秒・全体300秒以内。既知4世代live0、専用profile不在・ownport解放、context/browser/server閉鎖を確認した。任意Windows handles全域/全期間追跡は主張しない。既存importerは全件のstored runIdにトップ旧値 `october-wave2-login-resident-overlay-20261026` を用いるため、originalRunIdPrecisionPassed=false。元run `CMP-260910-1555-revalidation-20261030-11` はdetail/選別証拠に保持されるが、保存runIdの精度まで包括合格とはしない。住民未実証・B目的未達・coverage=false・親1555未完了とhelper原本不在の制限を維持する。

### CMP-261011-0035 F01.2.1 組織チームグループ戦役の住民観測追加（2026-11-01）

戦役 CMP-261011-0035 のアリシゼーション2 run を、公開選択観測 `docs/evidence/CMP-261011-0035/resident-observations.json` を出所に、累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` へ追記した。旧42 persona / 42 journey / 91 insight の全フィールドを保持し、10/10/17を追加して52/52/108とする。registrationSource=actual-resident-artifacts・trusted=false・observed-unverifiedを維持し、B0 coverageや固定P01〜P20への変換は行わない。IDは登録時付与（persona `ALIC-CMP0035-*`、journeyは各persona末尾 `-J1`）で、原観測にjourneyIdはない。

- run A `alicization-cmp0035-run-20261028`（初回、住民7体 alic-xa/xm/out/to/ta/ua/ya、観測8件）: sourceHeadは原本に検証headの明記がなく、戦役台帳の #4009 流し直し記述（`69de853d1f`）を根拠に `69de853d1fbad5744d6deb9cab98516be633cf9e` として登録した。人格・攻め口・目的は原本に記載がなく、役割と操作画像名からの推定を各宣言に明記した（部外者 OUT は観測なし）。観測者の割当も所在からの推定付与で、画像は暫定紐付け。殿の裏取りは1・2が誤報、3〜6が仕様どおり（改善案）、7が確定欠陥（チーム権限グループ一覧の内部コード直出し、PR #4206 で修正済み）、8が設計未定義の空状態（範囲外 UX 課題）。
- run B `alicization-cmp0035-run-20261030`（再確認、main `0f8354b879e6f58103e07d76606928ea499a4dbf`、住民3体 ta/to/ya）: 一般×素直は告知5件読了・未読0、スマホ片手×表示崩れは横パンなし、多言語en×隙間狙いは途中中断し殿が API で代行したため実施完了とはしない。確定2件（組織告知一覧の宛先漏れ PR #4240、390px で告知カードに1件しか見えない PR #4239）も住民insight側は未実証ラベルのままとする。範囲外の気づき（管理者ビュー切替ポップオーバーの被り、タップ対象の小ささ、戻る二重、初期スケルトン約5秒、組織の権限グループ画面に作成・編集ダイアログなし）は台帳の列挙を保持し、観測者割当は推定。

画像実体は含めず、private 原本 `.claude/evidence/CMP-261011-0035-alicization/`（版管理の非追跡。`alic1028/{xa,xm,out,to,ta,ua,ya,verify}/`・`alic1030/{r1,r2,r3,prep}/`、初回8観測の裏取り報告 `verify-report-alic1028.md`）への path 参照のみとする。再生成用copyは ignored `docs/prototypes/.b0-local/run-cmp0035-observations-20261101.json`（正本同一）。`beta-inventory-board-data.js` は通常generatorの出力ではなく、baselineの全fieldを保持して `b0RunOverlay` だけを正本へ置換した（baseline側は82件で旧正本91件に未追随だったため、今回で108件へ揃う）。通常validatorと自己検証全体は既知のGitHub snapshot参照集合不一致（CMP正本行数と参照抽出数）で失敗しており、overlay限定検査（`validateRunOverlay` の抜き出し実行と不正なjourney/sourceHeadの拒否、正本とdata.jsのdeepEqual）の合格と混同しない。

### CMP-261021-0717 UI9 住民観測（2026-11-05）

UI9の独立3住民観測を `docs/evidence/CMP-261021-0717/resident-observations-20261105.json` へ選別記録し、累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` の52/52/108を全保持して、3 persona / 3 journey / 3 insightを追記し55/55/111とした。元runは `CMP-261021-0717-ui9-20261105`、個別sourceHeadは `dc977b6724958111c149140ab83f0094b433bb78`。3件とも `actual-resident-artifacts` / `trusted=false` / `observed-unverified` とし、coverage・欠陥確定・task-list完了へ昇格しない。A/Bに原persona/journey IDがない部分は登録時付与を明記。Cの原ID `resident-c` / `resident-c-ui9` を衝突なしでそのまま使う。累積overlayの既存トップrunIdとenvironmentを変更しない。

選択画像はresident A予算画面、Bマイシフト、C管理者拒否の3枚を同ディレクトリへコピーし、raw JSONのprivate原本pathは証跡内に保持する。Aは公開・アーカイブ表示を確認したが予算消化の戻りを理解できず、一般会計0円は消化額と別の観測として既知CMP-261021-0652と分離。rootの03:32:06Z read-only照合ではARCHIVED/deleted=null、消化3/4がCANCELLED 9,600/12,000（SHIFT_DELETED、03:14:14Z）、allocation2 consumed0/deleted=null。Bの初回12月空表示はA公開より前で正常。月表示の復帰、未提出入力消失、アーカイブ後のシフト/交代導線、取消説明未発見は住民観測として保持し、原因を断定しない。strict selector/timeoutは自動操作失敗で、アプリ例外としない。Cの別組織404・予算管理者拒否はroot確認済み既存挙動。推測不存在は認可成功と扱わず、書込みAPI認可も未検証。

rootは3住民の原session正常終了、cleanup=removed、専用scratchと内部source copyの撤去を確認。元source worktreeは保持している。root API metadataでGitHub environment 0、本番environment作成なし、本番操作0も確認済み。選択画像6枚はrootが視認し、固定read-only 4 SELECTで住民fixture/DB後状態を確認した。新規確定bug 0、blocker昇格0。通常validatorの既知snapshot不一致FAIL、overlay限定検査、自己検証、静的board UI確認は別々に報告し、UI確認はrootのGO前には実行しない。既存importerの保存runIdがoverlayトップ旧runIdを使う精度制限も維持する。この記録時点のCMP-261021-0717は実装中。実装PRのmerge後に同docs PRへ正式完了JSON/MDとtask-list更新を追加する。

### CMP-261021-0717 UI9 静的ボード取込確認（2026-11-05）

静的ボードUIの最終版をroot承認下で1回確認した（先行失敗は別記）。HTML SHA256 `64d62b5cae580815a09d353844cb45d44232417bfeaf9473953b22dcbca220d4`（Git blob OID `5939210c58225795e1c168052903f5b4293b206d`）、生成JS SHA256 `355c66e99a952de8de9ffb5850367e2403023bef0ce6bc91705edee8ba2d8c8b`。外部要求遮断0、製品アプリ起動なし。初回111件・reload後111件、全行deepEqual、旧108件projection保持、新3件はすべてB4で表示し、persona/journey/run/evidence/screenshotPath/featureKey/stage/sourceの各表示確認成功。選択3 PNG pathと「自動テストのスクショ証拠あり」表示も確認した。board結果画像は `docs/evidence/CMP-261021-0717/board-new-three.png`（SHA256 `e50d7af44c2dd782fde9420c429de77734fa011e534c2a6f17438c80b5cf6606`）。UI receiptは `board-ui-20261105.json` に選別記録した。

初回UIは旧featureKeyがcanonical capabilityに無く、未設定stageへfallbackしたため新3件がB4検索で見つからず失敗した（receipt SHA256 `695478ce29b22ce92b707307d3185c00b0f4c117a065c6c3bc6436d370f25c30`）。新3件のみを既存capability keyへ合わせてB4解決し、再確認は全成功（receipt SHA256 `37efbc8824c455fd6850f1dea3a41a727547cf8dc2c3fbd2ba84cb54e771231f`）。最終runは50.060秒、撤収30.399秒で各予算180秒/120秒/全体300秒内。既知browser generation live0、profile不在、port解放、各client/server正常終了を確認し、generation snapshot欠落なし。外部通信は0件だった。

保存済みrunIdは累積overlayのトップ旧runIdとなる既存importer仕様のため `originalRunIdPrecisionPassed=false` を維持する。元runIdは各カード詳細・証拠に保持する。これは静的ボードの証拠であり、製品実機・DB検証やB0 coverage合格を意味しない。実装PR #4291が未mergeのため、task-listと正式完了JSON/MDはこのdocs PRにまだ含めない。docs PRもコードPRの全gate/merge後に正式完了内容を追加するまではdraftとする。

### CMP-261008-1253 R24 部分住民観測（2026-11-09）

前回登録時点の履歴（最新採用は次段）: 実結果:Cの人数表現を原表示「0件未割当」へ訂正後、通常generatorを1回実行してexit0の全量680 campaignを最終採用した。生成JS SHA256は `7f72c3725b73184e511c4b704ff161060e5317ec2d56e01b0195a9f1584eb938`。この新bytesで通常validator/自己検証全体を再実行し、L46 GitHub参照集合不一致で各exit1。602行baseline保持案は現台帳680行の78行を欠落させるため棄却し、途中候補のL37 CMP行数不一致FAILは `b0-overlay-checks-r24.json` に保存した。最終証拠は `b0-final-normal-output-r25.json`。overlay限定のコード抜き出し自己検証も取り直してexit0（empty・複数head/run受理、不正10例拒否）。正本/copy/通常生成overlayのdeepEqual、旧全field/トップrunId/environment保持を確認した。global snapshot同期済や全体greenへ読み替えない。

前回統合 `fa5aa4fae6b5ac04c1fbe632028f1c4b8d8129b1`／main `7dde81a72240a61650cafd0f78c4ee848da9df87` 追従後、通常generatorを1回実行して680 campaign（台帳CMP 680行／一意680件）を採用した。最新proofは `b0-main-follow-normal-output-r25.json`、生成JS SHA256 `06c1aee980e985a4ab7270c38bade1e4879a1f366ce51ad9cd7c52c88fd2c2b6`。実機はf938、初回de0は履歴、fresh CIは後続。64/64/120・旧61/61/118全field・run/environment・観測内容は不変。新bytesの通常validator/自己検証全体を各1回実行しactual結果を新proofへ保存した。overlay/validator hash不変により既存抜出しself-test exit0を同値再利用し重複実行しない。旧proofと候補を保持し、global検査とoverlay限定検査を区別する。

旧61 persona / 61 journey / 118 insightの全fieldとトップrunId/environmentをdeep保持し、実3 persona / 3 journey / B・Cの実観測2 insightだけ追加して64/64/120とした。選別証拠は `docs/evidence/CMP-261008-1253/resident-observations-r24-20261108.json`、部分採択は同directoryの `r24-partial-evidence.md`。persona/journey IDは登録時付与、原runId（r21 prefix）とsource f938を保持し、新integration de0cと混同しない。actual-resident-artifacts / trusted=false / observed-unverified / coverage=falseを維持する。A達成・B未達・C読み取り範囲達成、約44分、初期HTTP metadata中継の制約を保持する。新規確定bug0、正式完了・Issue close・台帳状態変更は行わない。ignored `.b0-local/run-cmp1253-r24-observations-20261108.json` は累積正本同一copy。生成とvalidatorの実結果は選別検証 `b0-overlay-checks-r24.json` へ記録し、既知global snapshot不一致FAILとoverlay限定検査を分ける。


### CMP-261008-1253 R25 静的ボードUI受入（2026-11-09）

静的ボードUIはRoot受入済み。`docs/evidence/CMP-261008-1253/board-ui-r25-20261109.json` に初回120/reload120、全25field deep一致、旧118原本/IDB投影保持、新B/CのB4カード表示を記録した。prototypeボード画像 `board-r25-B.png`・`board-r25-C.png` は原bytes/hashを保持しRoot実閲覧済み。住民private PNG本体は公開していない。current HTMLはrunId=originalRunId優先でoriginalRunId/sourceHead/trusted/sourceStatus/sourceEvidencePathも実保存し、今回120件のsource保持を確認した。run値そのものはカード本文に表示されない。generic originalRunIdPrecisionPassed=falseは全歴史runの意味精度を一括保証しない意味で、新B/C保存契約passedと分ける。旧版の常にトップrunIdを保存する制限を今回へ持ち込まない。fresh local IndexedDBを使用し、製品app/API/SQL/deployは0。total28.488秒/cleanup4.071秒、全cleanup検査合格、native Node/outer exit0をRootが確認した。旧2失敗は各Node1/cleanup正常/PNG0のhelper起因履歴として保持し、製品redへ昇格しない。最新通常生成/通常validator L46 FAIL/overlay限定passと、この静的UI passは別判定である。R24の3run/source f938/約44分/A達成・B未達・C読取範囲のみ/PDF取得未知/trusted=falseは不変。


最新main追従の採用は `docs/evidence/CMP-261008-1253/board-ui-main-bridge-r25-20261109.json`。現在統合 `af13a156be7ba03a2367c3ad92759c7d6ce3fb47`／main `038079b8c401645622024a5e6a6250be6c60b1a7`、通常generator1回exit0、台帳680行・一意680、生成680 campaign、生成JS SHA256 `07591fb6498abc4a8a05ff4d6c9dd2892c56463c06936c66441585e5cb67d7a7`。HTML raw同一、overlay/全B0 plan/120件25field純粋投影/新B・Cのfinding・feature/capability/decision/stage（B4）が旧受入入力と厳密同値のため、fa5/data06cの既存静的UI証拠を来歴不変で採用し、新ブラウザを実行していない。新bytesの通常validator/自己検証全体は各exit1/1で既存L46 FAILを保持する。実機は旧f938と差分影響評価を用い、fresh FE/通常CIは後続ゲート。


## CMP-261108-2026 H14 R2中断・R4正式探索の累積記録（2026-11-14）

旧73/73/136の全fieldとトップrun/environmentを保持し、R2中断の3/3/7とR4の3/3/7を追記して79 persona/79 journey/150 insight。R2は全員PARTIAL・OPERATION_DEADLINE・再訪未達、R4はrootが元目的/同session再訪を採択しfull-after/所有cleanup完了。原run/head/限界とtrusted=false/observed-unverified/coverage=falseを保持し、B4親/子stage未設定や新画像非公開を変えない。選別証拠はdocs/evidence/CMP-261108-2026/h14-r2-partial-resident-observations-20261114.jsonとh14-r4-resident-observations-20261114.json。正式summaryと台帳は本体の採択結果を記録し、docs PRのmergeとは別に扱う。通常generator/global既存L46 FAIL、限定overlay検証、最終bytes静的boardは別判定。新静的board検証はroot後段で行う。


2026-11-14のR14 fresh3登録は `docs/evidence/CMP-261028-2304/resident-observations-r14-20261114.json` を選別証拠として、累積正本へ3 persona / 3 journey / 2 insightだけ追加し67/67/122とした。旧64/64/120の全field、トップrunId/environmentと旧runEnvironmentsはdeep保持。原reportにないr1 runIdとr3 runId/sourceHeadはprivate root bindingのSHAで来歴を補足し、その旨を明記した。sourceは8afd06e6e06dddcd65f769be5e796baf0e83e28f、runはl1rr14dfb6。r1同名対象識別とr2テンプレート作成案内の2件だけ未実証の気づきとし、r3気づき0件・成功導線・未検証事項をjourneyへ保持する。trusted=false/observed-unverified/coverage不昇格、task-list/blocker変更0、private住民画像実体の公開0。

再生成用copyは `.b0-local/run-l1rr14dfb6-fresh3-20261114.json`。GitHub同期803参照成功後の通常生成は718 campaign。validatorは生成器と同じ優先度P1〜P5分離文法へ1行修正し、P3保留の誤拒否を解消した。通常generator・通常validator・overlay自己検証は各exit0、不正overlay10件拒否、優先度状態24件受理・誤分類16件拒否。静的boardはbase b040e7e06eca0380e87d2796a0a461294f2122eeの所有WT working filesであり、住民の製品source 8afdとは区別する。実配信HTML/dataは `docs/evidence/CMP-261028-2304/board-ui-r14-20261114.json` のhashで識別する。

最終の実保持境界はclockを固定せず、HEADの旧dataと同bytes HTMLで実IndexedDBへ120件を先にimportしraw snapshotを保存、自然時刻12.072秒経過後に新dataへ更新して122件をimportした。旧120の全field厳密deepEqual・新2のみ追加・重複0・reload全122不変を確認した。さらに隔離IDB内の新R1だけ人間用statusをinbox→plannedへGUI変更し、reload後も保存・sourceStatus=observed-unverified/trusted=false/出典不変・他121全field不変を確認した。これは人間用status保存の契約試験であり、正本overlayや実観測を確認済みへ昇格しない。カードと詳細を実閲覧済み、pageErrors/remote requests 0、context/browser正常閉鎖・native exit0。製品app/API/DB操作0であり、最新mainの製品実機・全coverage合格とは区別する。

予備検証の初回122→reload122・clock固定による期待投影一致・未整理のままの閲覧は、centralに原履歴を保持する。旧実IDB保持と人間用status保存の最終根拠は、上記の120→122自然clock試験（UI証拠staticBrowserBoundary）とする。

## L1-R R15前のmain観測統合（2026-11-14）

固定main `69afe179b70dfc6c72806471d52bac24e2502814` の79 persona / 79 journey / 150 insightと既存R14の3/3/2を、共通ID全field一致を確認して統合し82/82/152・20 runEnvironmentsとした。旧top runId/environmentと両側全fieldを保持する。台帳はmainのCMP-261108-2026完了記録とL1-R更新・別件CMP-261114-0713を保持し720一意・全行7列。通常generatorは統合正本のlocal copyからexit0、generated overlayは正本とdeepEqual、campaign集合は台帳720件と一致した。

GitHub再同期は実施していない。通常validatorと `--self-test-overlay` 全体は各exit1、GitHub参照集合不一致（L46）で停止した。既存validatorのoverlay関数・自己検証部分の限定実行は別判定でexit0、不正10例拒否。R15新住民の報告・登録、静的board/UI/IDB再試験、製品app/API/DB操作、公開送信はいずれも0。旧R14の67/67/122 UI証拠は当時の履歴であり、今回82/82/152や将来R15追加後のUI合格証拠へ読み替えない。R15実観測追加後の最終bytesで必要な検証を行う。


## L1-R R15新独立3住民の実観測登録（2026-11-14）

source8afd/run `l1rr15655c` の新3住民を、R14 fresh3と別persona/runとして登録した。旧82/82/152・20runの全field・top run/environmentをdeep保持し85persona/85journey/154insight・21runとする。選別正本は `docs/evidence/CMP-261028-2304/resident-observations-r15-20261114.json`。profile3/5/6・systemRole null、各GUI login1、desktop2/mobile390x844 touch1。原未認証2context閉鎖・browser前identity2拒否・既知未送信WRITE_BLOCKEDは別歴史として保持する。

r1 closure201対象1→r2本人userqueue通知2106/source1/scope11→confirm200→管理者confirmation MESSAGE/1of1をrootが裏取り。r2 private10不可視/未選択→自分会話9復帰・投稿2成功はSTOMP拒否としない。r3観戦拒否UI/WS ERRORは本文/購読相関未採取、自身live event1作成後の再入場で履歴残存・timer開始前00:00を観測した。marker混入未観測を全非漏洩証明へ拡張しない。

人工offline切替後のoffline表示継続と試合timer復元を未実証候補2件へ登録する。実回線断/自動再接続単独・永続要件・既存課題重複は未確定。製品修正・新CMP設計・確定不備昇格0。AC-36独立目的探索はroot資格で実施完了だが全動作greenではない。driver既定 `ac36Passed:false` のrawは不変、trusted=false/observed-unverified/coverage=falseを保持する。r1/r2/r3 create/update/deleteは1/0/0、2/6/0、1/0/0、全pending0/unknown false。R15runtime撤去・最終merge・支援CMP完了は先取りしない。再生成用copyは `.b0-local/run-l1rr15655c-fresh3-20261114.json`。


R15棚卸更新の通常GitHub読み取り同期は2026-11-14T07:21:17Z・806参照で成功し、既存L46の不足#4418を解消した。通常generator/validator/overlay自己検証は最終bytesで各exit0（不正10例拒否）、44feature/95capability・CORE25/非CORE19・blockers23・720campaign。台帳720一意・全7列を保持し、親/all164 P4・支援CMP完了先取り0・Signage別P1未着手を維持する。task-list commit `942ecd87428f54dde67b07d270fe62bc17abb63d` のraw LF bytesと生成pin SHAが一致する。Windows checkout CRLF由来のhash差はWTを同commit raw bytesへ合わせて通常再生成し、generator自体は変更していない。

最終実ボードは `board-ui-r15-20261114.json`、整合proofは `b0-r15-checks-20261114.json`。fresh実IndexedDBへ旧152をimport→自然clock7017ms後に最終新dataへ更新し154、旧152全field厳密deepEqual・新2のみ・重複0・reload154不変を確認した。B1の予約/大会試合カード2件と詳細を実閲覧し、隔離IDB内だけR1の人間用statusをinbox→plannedへGUI変更→reload保存、sourceStatus=observed-unverified/trusted=false/来歴不変・他153全field不変を確認した。正本overlayのstatus変更0。pageErrors/remote requests0、context/browser正常閉鎖・native exit0、製品app/API/DB操作0。HTML/実生成dataのhashをreceiptへ固定し、住民source8afdと混同しない。旧R14 UI証拠や先行helper失敗は履歴として保持し、今回の最終bytesへ読み替えない。

## L1-R followup 新3住民の実観測登録（2026-11-16）

固定登録base `3bad93f19e33291cb75e10bed7658cfcc6e6acdf` の85 persona / 85 journey / 154 insight・21 runを再計数し、旧record全field・top runId/environment・既存runEnvironmentsをdeep保持して88/88/155・22 runへ追記した。原runは `l1r-7a9502a2-fu261115-01`、製品観測sourceは `b8eefb7c8aa9913b4fa49ad4c8ce2ec9351a3b69`。登録用mainや後続修復headとは区別する。選別正本は `docs/evidence/CMP-261028-2304/resident-observations-followup-20261116.json`、検算は `b0-followup-checks-20261116.json`。原packet/画像実体・秘密・絶対private pathは公開せず、原artifactIdとSHA256だけで来歴を結ぶ。persona/journey/insight IDは登録時付与し固定P01〜P20へ変換しない。

admin06-02は権限初期設定dialog後の操作期限切れで目的未達・普通write0・driver native1。最終UI操作のUNKNOWN_OR_REJECTEDと業務write未知falseを区別する。member06-02は既存休業確認と通知既読のPOST200各1回・本人予約閲覧・共有リンク観戦へ部分到達し、休業影響理解と自然導線のみの観戦到達は未達。other06-02はスマホで自試合閲覧と一覧経由の再入場に到達、他scopeでは汎用取得失敗となったが実HTTP403は観測なし。06-03のadmin回復とmember controlled補足は同persona内に記録し、独立住民数へ加算しない。同socket MESSAGE→自動GET2件→UI新OTHERの受信成功は、通知producer0/受信未実証や元目的未達を上書きしない。

新insightはmember原観測の「開始前と後半timelineの同居」1件だけ。通常START後のstatus=SCHEDULED残留と進行中検索・再開CTAへの影響をrootが別途限定裏取りしてP2採択した来歴を区別し、試合開始状態同期の新CMPを台帳末尾へP2実装中で1行登録した。ellipsis・汎用エラー文・deadline原因は確定bugへ昇格しない。新旧ともtrusted=false / observed-unverified / coveragePassed=falseを保持し、親/all164・既存3残務の完了を先取りしない。

最新台帳は745 campaign、GitHub参照集合は834件。旧snapshot812件との差22件を確認後、既存正規sync moduleを専有stageへ束縛して成功・期待集合一致・CI query error0の時だけ採用した。通常generator・通常validator・overlay自己検証・diff checkは各native exit0、不正overlay10例拒否。44 feature / 95 capability・CORE25 / 非CORE19・blockers23。台帳とGitHub snapshotも更新する通常派生更新でありoverlay-onlyとは呼ばない。初回はsparseのB0 spec未展開でgenerator不合格、旧dataに対するvalidatorも不合格だった履歴を検算証拠へ残し、必要な既存spec展開後の成功と区別する。

最終静的ボードの証拠は [board-ui-followup-20261116.json](../evidence/CMP-261028-2304/board-ui-followup-20261116.json)。新隔離IndexedDBへ旧154件を実importしraw保存、自然時計経過後に新155件へ更新し、旧154全fieldの厳密一致・新1件だけ追加・重複0・reload155全field不変を確認した。新1件の人間用statusをGUIでinbox→plannedにしてreload保存、sourceStatus=observed-unverified・trusted=false・出典不変、他154全field不変を確認した。カード画像を実閲覧済み。context/browser/server正常閉鎖・既知所有PID/start世代不在・native exit0、pageErrors/remote requests0。Windows既存toolchainは読取借用のみ、WSL/runtime06借用0、製品app/API/DB操作0。前Windows試行は旧import途中24/154でassertion失敗・native1、正常closeと既知11世代不在を保持。2回目は意味上の契約に成功したがWindows CRLF入力由来のsourcePinとcommit raw LF不一致が判明し最終採用を保留した。正規入力をcommit raw bytesへ合わせ、通常再生成・全検査・最終LF bytesのfresh UI試験を改めて実施した。raw件数完了の有界受動pollで判定し、再import送信や時計固定で成功へ合わせていない。旧R15のUI証拠は流用しない。

最新main `0d42a48763a749aa0da8b677107e719b13ba9712` への通常追従では、台帳の独立した末尾追加だけが衝突した。最新mainの全台帳rawを保持して既存の試合状態同期P2行を末尾1行として再配置し、main側の新しいworktree運用CMP行と既存全行を保持した。B0 overlay・HTML・計画・分類はmain側変更0、d5f10fの88/88/155全fieldと再生成copyは不変。通常generatorで746 campaignへ更新し、生成sourcesのSHA5個は現commit rawと一致、通常generator/validator/自己検証/diff checkは各native0。参照番号集合は834件で変わらず、既成功の正規同期snapshot bytesを採用し再同期0とした。新しいGitHub状態の再取得成功とは主張しない。旧d5f10fの全8 CI成功は旧head履歴として保持し、新headのgreenへ流用しない。最終data bytesでは新隔離IDBのfresh静的UIを再資格した。自然clock4796ms、旧154→新155・旧全field保持・reload・人間status1件保存・他154不変・source flags保持を確認。profile不在・既知8世代不在・正常close/native0、全130.638秒。

## 戦役 CMP-261002-1602 のアリシゼーション住民観測の登録（2026-12-04）

確認通知の受信側（`/confirmations/{id}`、インボックスの確認必須、個人ダッシュボードの今やること・要対応、チーム/組織パネルの要対応ウィジェット、脱退後の扱い）を探索した住民3体を、累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` へ追記した。旧 94 persona / 94 journey / 160 insight（runEnvironments 25）の全フィールドを保持し、**旧 94/94/160 → 新 97/97/169**（runEnvironments 26）とする。公開選択観測は `docs/evidence/CMP-261002-1602/resident-observations.json`。

- runId は `alicization-cmp1602-20261202`（原本に ID が無いため登録時付与）。sourceHead は FE ブランチの検証 head `db14bf99f`（BE を含む）、実施日 2026-12-02。登録時の main や後続 head とは区別する。persona/journey/insight の ID も登録時付与で、固定 P01〜P20 へは変換しない。
- 住民: 一般×素直（受信者メンバー。目的達成・新規気づき0）、スマホ片手×表示崩れ（390/360 幅、ja と de。insight 7）、一般×隙間狙い（配下チームだけを脱退した人。insight 2）。
- insight 9件は全て `registrationSource` 住民観測・`trusted=false`・`status=observed-unverified`・`coveragePassed=false`。殿が確定し修正済みの3件（de の長い見出し 2f3fb1253、確認ページの de 長語折り返し 99ee0c369、配下チーム脱退後に上位組織宛て確認通知を読めて confirm できる漏れ BE 711922c08・回帰テスト ConfirmableNotificationMembershipLeaveIT）も、住民 insight 側は未実証ラベルのままとし、確定・修正の事実は別フィールド `confirmedDefect` と観測 JSON の `confirmedDefects` に分けて記す。残る6件（トーストのヘッダー重なり、お知らせのタブ切れ、カレンダー祝日名の切れと de の英語残り、アンケートのアイコンの画面外、小さいタップ領域、メンバーがチームの送信済み通知一覧を見られる点）は未実証の気づき。
- 画像実体はコミットしない。private 原本（`/tmp/claude-0/-home-user-mannschaft/0bbfcd05-4a05-57a7-852b-847426a6a679/scratchpad/alic/{r1,r2,r3,tono,tono2}/`）への path 参照と SHA256 だけを残す。この場所は揮発する scratchpad で、後から再取得できるとは限らない。
- 検証: overlay 限定検査（`validateRunOverlay` と `--self-test-overlay` ブロックの抜き出し実行）は 97/97/169 を受理し、不正10例を拒否してexit0。通常 validator（`node docs/prototypes/validate-beta-inventory-board.mjs`）は台帳の新配置（月別ファイル）で CMP 正本行数と参照抽出数が一致せず、今回の変更と無関係に失敗する。これは overlay 限定検査の合格とは別で、通常 validator の合格ではない。
- ボード再生成（`generate-beta-inventory-board-data.py`）は実行したが、台帳の新配置に生成器が追従しておらず `beta-inventory-board-data.js` の差分が約9万行に膨らんだため採用せず戻した。よって `beta-inventory-board-data.js` の `b0RunOverlay` は今回の追加を含まない（未実施）。再生成用 copy `.b0-local/run-cmp1602-20261202.json` は作業後に削除した。

## アリシゼーション2回分の未実証の気づきの登録（2026-12-06）

アンケート・回覧板の下書き可視性（2026-12-05）と、回覧の一覧と詳細の閲覧範囲（2026-12-06）を探索した住民7体の観測を、累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` へ追記した。旧 97 persona / 97 journey / 169 insight（runEnvironments 26）の全フィールドを保持し、**旧 97/97/169 → 新 104/104/191**（runEnvironments 28）とする。公開の観測 JSON は `docs/evidence/observations/alicization-20261205-06/resident-observations.json`。

- runId は `alicization-cmp2258-post-20261205`（住民4・insight 15）と `alicization-cmp0222-20261206`（住民3・insight 7）。原本に ID が無いため persona/journey/insight の ID は登録時付与で、固定 P01〜P20 へは変換しない。sourceHead は登録時の main 先頭 `e2b8bda82` で、観測時の head とは限らない。
- 全 insight は `registrationSource` アリシゼーションテスト・`trusted=false`・`status=observed-unverified`・`coveragePassed=false`。仕様か漏れかは未確定で、確定した欠陥は含まない。
- 既存エントリとの照合（公開トップ、数字 ID リンク、ドロワーのポップオーバー、44px 未満のタップ領域など）では、同内容の既存 insight は見つからなかったため、再観測扱いにせず全て新規として登録した。
- 証跡のスクリーンショットは scratchpad（非公開・揮発）にあり、コミットしない。`screenshotPath` は null。
- 検証: overlay の JSON 構文・件数・ID 一意・persona/journey/insight の相互参照を限定検査した。通常 validator（`validate-beta-inventory-board.mjs`）は台帳の新配置のため今回の変更と無関係に失敗しうるが、これは通常 validator の合格ではない。`beta-inventory-board-data.js` の `b0RunOverlay` は今回の追加を含まない（ボード再生成は未実施）。

## シフト戦役（CMP-261203-1211 ほか）のアリシゼーションの気づきの登録（2026-12-09）

シフト表のアーカイブ解除・確認ダイアログ・公開通知のリンク先を探索した住民5体の観測を、累積正本 `docs/evidence/CMP-261015-1510/resident-overlay.json` へ追記した。旧 104 persona / 104 journey / 191 insight（runEnvironments 28）の全フィールドを保持し、**旧 104/104/191 → 新 109/109/195**（runEnvironments 29）とする。公開の観測 JSON は `docs/evidence/observations/alicization-20261209-shift/resident-observations.json`、探索全体の記録は `docs/evidence/CMP-261203-1211-exploratory.md`。

- runId は `alicization-cmp1211-20261209`（原本に ID が無いため登録時付与）。persona/journey/insight の ID も登録時付与で、固定 P01〜P20 へは変換しない。sourceHead `a3678fd8d` は観測時の main 先頭の推定値（#5543 取り込み後・#5575 より前。探索用 worktree は撤去済みで再確認できない）。
- 住民5体（MANAGE_SHIFTS 付き副管理者、ADMIN、権限なしの一般メンバー、スマホの担当メンバー、別チームの管理者）を全員 persona/journey として登録した。権限なしの一般メンバー（r3）は結果の記録ファイルが残っていないため、journey の `executionCompleted` は false とした。
- insight 4件は本戦役の差分外の未実証の気づき（ステッパーにアーカイブの段が無い、公開通知の本文からどの表か分からない、ダッシュボードの 44px 未満のタップ領域、マイシフトのカードで枠名が切れる）。全て `registrationSource` アリシゼーションテスト・`trusted=false`・`status=observed-unverified`・`coveragePassed=false`。タップ領域は既存の ALIC-CMP2258-R3-20261205-I002 の再観測、ステッパーは台帳 CMP-261203-1215 に近い内容で、いずれも別エントリとして残した。確定して #5575 で修正した欠陥 ALIC-1〜3 は insight に含めない。観測者の割当（ステッパーを r1 とする等）はスクリーンショットの出所からの推定。
- 証跡のスクリーンショットは scratchpad（非公開・揮発）にあり、コミットしない。`screenshotPath` は null。
- 検証: `validateRunOverlay` を抜き出して累積 overlay に適用し、109/109/195 の受理と ID 一意を確かめた。通常 validator（`validate-beta-inventory-board.mjs`）の合格ではない。`beta-inventory-board-data.js` の `b0RunOverlay` は今回の追加を含まない（ボード再生成は未実施）。

## CMP-260905-0514 ログイン後の独立3住民観測（2026-12-20）

累積正本の旧115 persona /115 journey /201 insight・31 runの全fieldとトップrunId/environmentを保持し、3/3/3・1runを追記して118/118/204・32runとする。元runは`cmp0514-alicization-261220-run4`、sourceは`7828999f8d2ca62a295249493105f2935caeff37`。原resident IDを保持し、persona/journey IDだけ登録時付与。選別正本は`docs/evidence/CMP-260905-0514/resident-observations-20261220.json`。秘密・本人値・画面rawを公開せず、root実見済み6画像と原reportのhashで来歴を結ぶ。

全3ログイン目的の達成と未実証観測3件の状態を分離し、`actual-resident-artifacts / trusted=false / observed-unverified / coveragePassed=false`を維持する。旧sourceの押印エラーはmain #5967で解消済み。TODOラベル・小control・他403は仕様/現main未照合で確定不具合にしない。生成dataは既存global snapshotを更新せず`b0RunOverlay`だけを同期する。通常generatorは既存Phase2分類が現45機能・能力集合と不一致でexit1。通常生成成功とは扱わず、既存dataのglobal値を保持して正本overlayだけを同期した。通常validatorと自己検証全体は既存CMP正本行数不一致（L79）で各exit1、既知snapshot不一致より手前で停止した。合格へ換算しない。既存validatorのoverlay宣言部分限定検査はexit0・不正10例拒否。通常validator全体の合格とは別名で記録する。旧dataは97/97/164で、既存正本との差18/18/37件を同期してから今回3/3/3件を追加した。共通IDの既存値変更0・削除0・trust昇格0、data overlay外はdeepEqual。ボードUI再試験や現mergehead製品実機を行ったとは主張しない。
