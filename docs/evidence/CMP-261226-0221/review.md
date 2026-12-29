# CMP-261226-0221 検分記録（実装 PR #6492）

- 検分日: 2026-12-27（UTC）
- 検分者: Claude（書いた側と別の独立エージェント。読み取り専用）。Codex は OpenAI 組織の設定で起動できないため、マスター承認済みの Claude 検分で代替。
- 対象: `git diff bc4429076^1 bc4429076`（#6492 のマージ差分、PR head fc3686985）
- 観点: `.claude/commands/検分.md` の品質ゲート。紹介 ID を取る全経路の隠蔽、置き換え方式の正しさ、仕様・FE との整合、テストの実効性、ArchUnit 凍結ストアの変化。

## 総合判定（一次）
条件付き合格（重大なし、中 1 件、軽微 3 件）

## 要点
- 紹介 ID を取る API は MemberProfileController の GET/PUT/DELETE `/members/{id}`・PATCH `/{id}/self` と MemberProfilePhotoController の GET/POST `/{id}/photo` の 6 本で、全部が `ProfilePageConcealment` を通る（MemberProfileService.java 80-84, 132-133, 153-162, 174-175、MemberProfilePhotoAccessPolicy.java 28-33, 50-53, 65-66）。FE が使う 6 本（useMemberProfileApi.ts 115-153）と一致。並べ替えはページ ID で認可し件数を常に数えるため漏れない。
- TeamPageService の判定はすべて PAGE_NOT_FOUND を投げ（サブタブの 403 も変換済み）、置き換え後は区別がつかない。MEMBER_009 は閲覧・在籍・本人一致の後でしか出ない。写真 POST は認可が読込・検証より前。
- 置き換えは PAGE_NOT_FOUND だけで、ほかの例外は投げ直す。閲覧できる会員・管理者の応答は不変。ページ ID を取る操作では使っていない。
- 仕様書 F06.2 :359 に追記済み。FE 本体は MEMBER_001/003 を参照しない。
- MemberScopeContractIT の ProfileExistenceConcealment と OrgMemberProfileViewContractIT の新テストは MockMvc で実 HTTP 経路を通り、実在・不在の status と本文全体を突き合わせ、書き込まれないことも確かめる。期待を変えた既存テストは妥当。
- ArchUnit 凍結ストアから消えた 6 行は、すでに解消済みの違反の自動整理（DataExportService は #6305 で DTO 化済み）で、新しい違反を隠さない。

## 中の指摘
M1. 夜間の認可巡回の例外台帳 `backend/src/test/resources/authz_patrol/known_violations.tsv` の 15, 16, 94-97 行（GET・DELETE・GET photo × 他テナント管理者・部外者の CHILD_EXISTENCE_HIDING）が残っており、「直ったのに台帳に残る行は赤」の規則で夜間巡回が赤になる見込み。

## 軽微な指摘
1. `z_c_1/flip_inventory.tsv` 57-61 行が V4 の期待を MEMBER_001 のまま記録（経緯の一覧で CI 影響なし）。
2. 競合時に MemberPageWriter.lock 等が PAGE_NOT_FOUND を返し得るが、認可を通った正当な利用者にしか起きず漏れではない。
3. 以前からの不整合: チームの非表示紹介で、会員の詳細 GET は 200 だが写真 GET は PROFILE_NOT_FOUND（漏れではない）。

## 対応
- M1: 追補 PR #6549（2026-12-27T23:44Z マージ）で例外台帳から 6 行を削除した（POST photo の SERVER_5XX 2 行は別課題として残す）。
