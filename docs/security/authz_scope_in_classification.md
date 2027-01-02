# 認可の5区分 分類台帳（範囲内 API 全行）

> 戦役: CMP-261216-0851「認可の根治 第一陣」
> 台帳本体: [`authz_scope_in_classification.tsv`](authz_scope_in_classification.tsv)（1012 行。CMP-261227-2201 で 27 行を追加・6 行を削除して元 TSV に揃えた）
> 検査: `node scripts/authz-scope-in-classification-check.mjs [--strict]`
> 区分の定義: 絵図隊の `docs/security/authz_entry_contract_map.md` §1（PR #5860）。**本書と台帳は、その定義が main に入っていることを前提にする。**

先行リリース範囲内の全 API（`docs/features/early_release/scope-in-screen-apis.tsv` の scope=in の行）を、認可の5区分に分類した記録である。次に作る機械巡回試験が「このAPIは未認証で成功してよいか」「所属なしで成功してよいか」を区分から判定するための入力になる。**区分の誤りは、そのまま試験の偽陽性・偽陰性になる**ため、確かめられない行は埋めずに `UNDETERMINED` で残している。

## 列の意味

| 列 | 意味 |
|---|---|
| `method`・`path` | 元 TSV の行をそのまま指すキー。台帳のキー集合は元 TSV の scope=in のキー集合と完全一致する |
| `handler` | 対応する Controller の `FQCN#メソッド名`。1行が複数ハンドラに割れる場合（例: `POST /api/v1/bulletin/threads` は JSON と multipart）は `;` 区切り。見つからなければ `UNRESOLVED`（現在 0 件） |
| `classification` | `PUBLIC`（公開）／`SELF`（本人スコープ）／`SCOPE_MEMBER`（スコープ所属）／`ADMIN`（管理）／`DELEGATED`（委譲権限つき）／`UNDETERMINED`（未確定） |
| `scope_source` | スコープの取得元。`PATH`／`QUERY`／`BODY`／`MULTIPART`／`RESOURCE_LOOKUP`（資源 ID から持ち主スコープを逆引き）／`NONE`。複数は `+` |
| `decision_method` | `MARKER`（アノテーションや `SecurityConfig` から機械的に決まった）／`CODE_READ`（Service や門のコードを読んで決めた）／`MAP`（絵図隊の対応表の区分をそのまま採った。掲示板・タイムライン） |
| `rationale` | 決め手のコード位置。`相対パス#メソッド名`、またはマーカー名。行番号は使わない。`※` の後ろは決め手の呼び出しや補足 |

### 判定の流れ

1. `MARKER`: `SecurityConfig` の `permitAll()` に一致、または `@IntentionallyPublic` → `PUBLIC`。`@SelfScopedEndpoint` → `SELF`。`hasRole('SYSTEM_ADMIN')`（`SecurityConfig` または `@PreAuthorize`）→ `ADMIN`。`@PreAuthorize` の `isScopeAdmin`・`adminRoleChecker` → `ADMIN`。
2. `CODE_READ`: 残りの行は、Controller から Service・門まで呼び出しをたどって、権限名を引数に取る判定（`hasPermission` 系）→ `DELEGATED`、ロール ADMIN（権限名なし）を要求する門 → `ADMIN`、在籍・ロール下限・資源の可視性だけの門 → `SCOPE_MEMBER`、`SecurityUtils.getCurrentUserId()` だけで自分の行に絞るもの → `SELF` とした。機械走査で候補の門を洗い出したあと、型ごとに代表の Service・門を読んで確かめた。`SELF` かつ `CODE_READ` の111行は、ハンドラから Service・門まで呼び出しをたどって所属・在籍・ロールの検査が無いことを確かめ、根拠欄の末尾に `;VERIFIED` を付けた（確認の結果、所属検査があった6行は `SCOPE_MEMBER` に直した）。`SCOPE_MEMBER`・`ADMIN`・`DELEGATED` の `CODE_READ` 行は機械走査と代表読みまでで、`VERIFIED` は付けていない。巡回試験で食い違いが出たら台帳側を疑うこと。
   - 陣 A4-5 T1（CMP-261201-2347）の抽出是正で範囲内に新たに出た 373 行も同じ手順で CODE_READ（一部 MARKER・MAP）で分類した。`;VERIFIED` は同じ規則で `SELF` かつ `CODE_READ` の行（42 行）にだけ付け、他の区分の行からは外した。
3. `MAP`: 掲示板・タイムラインは、絵図隊の対応表（`authz_entry_contract_map.md` §2）の区分をそのまま採った。

### 区分を当てはめるときの取り決め

- **分岐で門が変わる行は主経路の区分**を採り、根拠欄に `BRANCH_ESCALATION` と書く（絵図隊の §3.6 に合わせた）。例: `POST /api/v1/organizations`（親組織を指定したときだけ管理）、`/users/me/blog/posts/**`（共有サービスの TEAM・ORG 分岐だけ委譲権限）、`filter=unread` だけ管理の2行（MAP）。
- **スコープ種別によって所属を要する行**（PERSONAL は不要、TEAM・ORGANIZATION は必要）は `SCOPE_MEMBER` とし、根拠欄に PERSONAL の例外を書く（カレンダーレイヤーの更新・削除、行動メモの作成など）。
- **`SELF` は「所属を要さず通る」ことを意味する**。自分の行だけを対象にするもの、認証だけで通るもの（`slug-available`、検索、設定の取得など）を含む。スコープの取得元が `NONE` でない `SELF` は、スコープ ID を受け取りながら所属を検査していない行である。とくに自分の設定行だけを読み書きして検証しない行は、根拠欄に `SCOPE_UNCHECKED` と書いた。
- **`ADMIN` には2種類ある**。スコープの管理ロールを要するものと、`SYSTEM_ADMIN` を要するもの（根拠欄が `SYSTEM_ADMIN:` で始まる）。絵図隊の定義では後者は「区分外: 運営」だが、今回の値の集合に区分外が無いため `ADMIN` にして、根拠で見分けられるようにした。巡回試験は `SYSTEM_ADMIN:` を先に拾って別扱いにすること。
- **本人または管理**の門（`checkOwnerOrAdmin` 等）は `ADMIN`、**本人または委譲権限**は `DELEGATED`（絵図隊 §1.2 の境目②）。
- `SecurityConfig` の `permitAll()` に一致するが `@IntentionallyPublic` が無く `@AuthorizedInService` が付いている3行（`parental-consent/approve|reject`、`contact-invite/{token}`）は、定義の判定順の1（permitAll に一致）に従い `PUBLIC` とした。

## 更新手順

1. 範囲内の API が増減したら、元 TSV を再生成する（手順は元 TSV の先頭コメントを参照）。
2. 台帳に行を足す・消す。キーは元 TSV の `method`・`path` をそのまま使う。
3. 区分を変えたら、根拠欄を必ず新しい決め手に書き換える。判定方法が `MAP` の行を変えるときは、絵図隊の対応表と食い違わないようにする（対応表側を直すのが先）。
4. 検査を走らせる（下記）。

## 検査の走らせ方

```bash
node scripts/authz-scope-in-classification-check.mjs            # 構造の違反だけで exit 1
node scripts/authz-scope-in-classification-check.mjs --strict   # UNDETERMINED・UNRESOLVED が残っていても exit 1
```

検査する内容は、キー集合が元 TSV と完全一致（欠落・余剰・重複なし）、区分・取得元・判定方法が許された値、`handler` と根拠が空でないこと。件数（区分・判定方法・取得元ごと）と `UNDETERMINED`・`UNRESOLVED` の件数を出力する。

CI では `backend-ci.yml` の `detect` ジョブが全 PR・merge group で走らせ、必須チェック「Compile & Test」が合否を判定する（CMP-261227-2201。`--strict` は付けない）。API が増減する PR は、元 TSV の再生成（同じジョブが強制する）に合わせて本台帳を直さないとマージできない。行を足すと夜間の認可巡回の対象が増えるので、DELEGATED の行は `delegated_contracts.tsv`、パスに資源 ID 変数を持つ行は `child_existence_contracts.tsv`（どちらも `backend/src/test/resources/authz_patrol/`）にも足すこと。この2表の追従は PR の段階では検査していない。

## 既知の未確定（受け入れ条件 AC-2 の残り）

`UNDETERMINED` は **8 件**。いずれも `GET|POST|DELETE /api/v1/me/guardianship/**`（保護者が子の代わりに子のデータを見る・切り替える）である。認可は保護者リンク（`GuardianshipSwitchService#evaluateSwitch`）という**利用者どうしの関係**で決まり、スコープ所属・本人の行・管理ロール・委譲権限のどれにも当てはまらない。区分の定義に「関係による認可」を足すか、`SELF` や `DELEGATED` に寄せるかは、定義側の判断が要るため、推測で埋めていない。

## CMP-261227-2201 で足した行の判断

- `GET /api/v1/users/{userId}/followers`・`following` は `SELF`。対象利用者の公開設定（PUBLIC／相互フォロー／非公開）だけで決まり、チーム・組織への所属を要さない（上の「`SELF` は所属を要さず通ることを意味する」）。
- `/api/v1/me/support-access/**` は `SELF`。grant 行に記録された本人か保護者だけを対象にする。

## 読んでいて気づいた認可の疑い（起票はしていない）

- `PATCH /api/v1/organizations/{orgId}/translations/{id}/status`: Controller は組織への在籍（`checkScopeContentAccess`）だけを見る。隣の `publish` は管理を要するので、状態変更に管理や権限が要らないのか確認が要る。翻訳管理の画面の範囲外化（CMP-261217-2355）で、組織の翻訳 API 4 本は範囲内画面の一覧と本台帳から外れたが、BE の API は開いたままなので、この疑いは残る。
- `GET|PUT /api/v1/dashboard/widgets`、`/teams/{teamId}/care-overrides/**`: `scopeType`・`scopeId`・`teamId` を受け取りながら所属を検査しない（自分の行だけを読み書きするため実害は小さいが、`moduleService` 経由で他スコープの情報が返りうる）。
- `POST /api/v1/organizations/{orgId}/broadcast/audience-preview`: 在籍（`checkMembership`）だけで、配信の権限（`broadcast` 本体は委譲権限つき）を見ない。
