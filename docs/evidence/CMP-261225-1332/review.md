# CMP-261225-1332 / CMP-261216-1118 検分の記録

- 対象: main に入った最終版の 3 つの PR
  - [#6395](https://github.com/Mannschaft2026/mannschaft/pull/6395)（サーバー側。head 306ad48192941ef395eef4c5c2cb7727519cb302）
  - [#6396](https://github.com/Mannschaft2026/mannschaft/pull/6396)（画面。head 80cb306554dfcc8dc7dadc65f10dc3871a332943）
  - [#6808](https://github.com/Mannschaft2026/mannschaft/pull/6808)（拒否の理由の文。head 2ed7177da9c51cc2a1e63cf132a961b6cc746ace）
- 検分者: Claude（独立した文脈のサブエージェント。読み取りだけ）。日付 2026-12-29（UTC）
- 既定の検分者 Codex を使わなかった理由: この作業環境では Codex CLI がログインしておらず、使えなかった
- これより前の検分の記録について: 実装中に PR #6369（#6395 の元）を Codex で検分し、指摘なしだった。ただし、その記録のファイルは作業環境の入れ替わりで消えた。このため、main に入った最終版の 3 つの PR を、改めて上の検分者が検分し直した

## 判定: 合格

重大・中の指摘はない。軽微な指摘が 2 件あり、どちらも CMP-261230-0611 として P5 で起票した。

## 確かめたこと

- **入口**: チーム・組織のメンバーの除名とロール変更の入口は、次の 3 つだけ。すべて `RoleService#requireActorMayRevokePrivilegedTarget` を通る。
  - TeamController・OrganizationController の PATCH `/role` と DELETE
  - AdminDashboardController の PATCH
  - `assignRole`
- **ほかの経路**:
  - ブロックは `checkCanBlock` で、同じ立場以上を ROLE_005 で拒否する。
  - `transferOwnership` は、現職の ADMIN でないと ROLE_001。
  - 権限グループの割当（PUT）は ADMIN だけ。
  - 退会のときの強制委譲（RoleSuccession）は、内部の経路だけ。
  - FE で除名・ロール変更の API を呼ぶ画面は `MemberTable.vue` だけ。
- **判定の順**: どちらも規約 §3.6.1 と仕様どおり。ADMIN の人数は漏れない。
  - `changeRole`: 変更先のロールの存在（ROLE_001）→ ADMIN への昇格（COMMON_002）→ ROLE_021 → ROLE_022 → TEAM_073・FEATURE_GATE_001 → 最後の管理者（ROLE_004）。
  - `removeMember`: ROLE_021 → ROLE_022 → 最後の管理者。
- **自分と SYSTEM_ADMIN**: 自分自身は対象から外れる。SYSTEM_ADMIN を見分ける分岐は足されていない。
- **判定の後に対象のロールが変わる件（TOCTOU）**: 操作者と対象の users 行を先にロックするので、同時の昇格・降格とは順番に処理される。チームでは、ロール行を読み直した後にもう一度判定している。
- **テスト**: `DeputyCannotRemovePeersContractIT` が、次の組み合わせをすべて押さえている。拒否のときに状態が変わらないことも確かめている。ADMIN が 2 人のときの除名は修正前に 204 だったので、修正前は red になる。
  - スコープ：チーム・組織、ADMIN 1 人・2 人
  - 操作：除名、降格（MEMBER・GUEST・SUPPORTER）、上書き付与、旧管理画面
  - 応答：部外者・他テナント・SYSTEM_ADMIN 単独は COMMON_002、割当を持つ対象は ROLE_021
- **FE**:
  - 古い表示のまま押したときは、ROLE_021・ROLE_022・ROLE_004・ROLE_005 の理由を出し、一覧を取り直す。
  - 自分の行の判定は、利用者 ID の型が合っている。
  - #6808 の 6 言語の訳は意味がそろっていて、ロールの呼び名は common.json と合っている。

## 軽微な指摘（CMP-261230-0611 で起票）

1. 副管理者に出る注記（`member_menu.peer_admin_only`。ja は「管理者・副管理者の除名・ロール変更は、管理者だけができます」）が、自分の行は操作できることと食い違う。文字どおり読むと「自分のことも変えられない」と取れる。BE の ROLE_022 の既定文も、「自分以外の」副管理者だと言っていない（FE はこの文を画面に出さない）。
2. `MemberTable.peerAdminOnly.spec.ts` は、チームの範囲でしか部品を組み立てていない。組織の画面にも同じ props を渡していることはコードで確かめたが、組織の範囲で行の出し分けを固定する FE のテストはない（BE の IT は、チーム・組織の両方を回している）。

## 確かめられなかったこと

- 招待・参加申請の承認・移籍の経路で、既存の ADMIN・DEPUTY_ADMIN のロールが上書きされるか。コードは読み切っていない。ほかのコントローラにロールを書き換える入口が無いことだけを、grep で確かめた。
