/**
 * CMP-261216-1827 PR-2（FE）大会の公開ページ 実機 E2E 用 seed スクリプト
 *
 * 前提: seed-e2e-data.js が先に実行済みであること（ユーザー・主催者 e2e-admin）。
 * 本スクリプトは自前の組織・チーム・大会だけを足す（既存データを書き換えない）。べき等（何度流してもよい）。
 *
 * 投入内容:
 *   組織
 *     - 公開組織 cmp1827-public-org（大会を持つ）
 *     - 非公開組織 cmp1827-private-org（visibility=PRIVATE。PUBLIC の大会を 1 つ持つ＝組織が非公開なので 404）
 *     - 公開組織 cmp1827-empty-org（大会 0 件）
 *     - visibility=PUBLIC でも公開組織の条件を満たさない組織（どれも PUBLIC の大会を 1 つ持つ＝一覧・詳細とも 404）:
 *       アーカイブ済み cmp1827-archived-org（archived_at あり）・承諾前 cmp1827-provisioned-org（lifecycle_status=PROVISIONED）・
 *       論理削除済み cmp1827-deleted-org（deleted_at あり。組織に「停止中」の状態は無いので、止めた組織の代わりに削除済みで確かめる）
 *   主催組織の管理者: e2e-admin を公開組織・非公開組織の ADMIN にする（実機のロール横断。ログイン済みでも公開範囲が変わらないことを見る）
 *   チーム（D-3 の名前の出し分け）
 *     - 公開チーム A・B（PUBLIC・公開組織に ACTIVE 加盟）→ 名前と slug
 *     - 非公開チーム（MEMBERS_AND_ABOVE・公開組織に ACTIVE 加盟）→ 名前だけ（slug なし）
 *     - 非加盟チーム（公開組織に加盟していない）→ 名前 null（「—」）
 *     参加登録の表示名（display_name）は NULL にして、チームからの名前解決を通す
 *   公開組織の大会
 *     - LEAGUE（PUBLIC・IN_PROGRESS）: 部門「1部」（4 チーム・節 1・試合 2〔スコアあり・日時 null〕・順位表あり）、
 *       部門「2部（未計算）」（2 チーム・節なし・順位表なし）
 *     - KNOCKOUT（PUBLIC・IN_PROGRESS）: 部門「本戦」（準決勝 2 試合〔1 つは BYE〕→ 決勝 1 試合。next_match で結ぶ）
 *     - GROUP_KNOCKOUT（PUBLIC・OPEN）: 部門「グループA」（グループの節 1・順位表あり）と部門「決勝トーナメント」
 *       （BE の FixtureService.generateMatchdays は GROUP_KNOCKOUT の全部門をリーグとして生成し next_match を入れないので、
 *       その生成どおり next_match 無しの節 1・試合 1。公開ページはマトリクスで出る。トーナメント表の実機確認は KNOCKOUT で行う）
 *     - 非公開大会（MEMBERS_AND_ABOVE）・下書き（DRAFT）・中止（CANCELLED）→ 一覧に出ず、直打ちは 404
 *   非公開組織の大会: PUBLIC・IN_PROGRESS（組織が非公開なので 404）
 *
 * 出力: backend/scripts/cmp-261216-1827-seed-summary.json（.gitignore 済み。実機 spec が読む）
 *
 * 実行: node backend/scripts/seed-cmp-261216-1827-public-tournaments.js
 *   （E2E_DB_PORT / E2E_DB_USER / E2E_DB_PASSWORD / E2E_DB_NAME で接続先を変えられる。
 *    e2e-admin をメールの検索キーで引くので、ci プロファイルの BE なら seed-e2e-data.js と同じく MANNSCHAFT_E2E_CI_PROFILE=true を付ける）
 */

const fs = require("fs");
const mysql = require("mysql2/promise");
const { emailLookupForTest } = require("./e2e-email-lookup");

(async () => {
  const conn = await mysql.createConnection({
    host: "127.0.0.1", port: Number(process.env.E2E_DB_PORT ?? 3306),
    user: process.env.E2E_DB_USER ?? "mannschaft",
    password: process.env.E2E_DB_PASSWORD ?? "mannschaft",
    database: process.env.E2E_DB_NAME ?? "mannschaft",
    charset: "utf8mb4", // 二重エンコード再発防止のため接続文字コードを明示
  });

  const now = new Date().toISOString().slice(0, 19).replace("T", " ");
  const [[creator]] = await conn.execute("SELECT id FROM users ORDER BY id LIMIT 1");
  if (!creator) throw new Error("users が空。先に seed-e2e-data.js を流すこと");
  const CREATED_BY = Number(creator.id);

  /** SELECT で 1 行引けなければ INSERT して引き直す（べき等）。 */
  async function ensure(selectSql, selectParams, insertSql, insertParams) {
    let [[row]] = await conn.execute(selectSql, selectParams);
    if (!row) {
      await conn.execute(insertSql, insertParams);
      [[row]] = await conn.execute(selectSql, selectParams);
    }
    return Number(row.id);
  }

  // ============================================================
  // 1. 組織
  // ============================================================
  async function ensureOrg(slug, name, visibility) {
    const id = await ensure(
      "SELECT id FROM organizations WHERE slug = ?", [slug],
      `INSERT INTO organizations
        (slug, name, org_type, parent_organization_id, prefecture, city,
         visibility, hierarchy_visibility, supporter_enabled, version, created_at, updated_at)
       VALUES (?,?,'COMMUNITY',NULL,'東京都','千代田区',?,'FULL',1,1,?,?)`,
      [slug, name, visibility, now, now],
    );
    await conn.execute("UPDATE organizations SET visibility = ?, archived_at = NULL, deleted_at = NULL WHERE id = ?", [visibility, id]);
    return id;
  }
  const PUBLIC_ORG = { slug: "cmp1827-public-org", name: "CMP1827公開大会組織（テスト）" };
  const PRIVATE_ORG = { slug: "cmp1827-private-org", name: "CMP1827非公開組織（テスト）" };
  const EMPTY_ORG = { slug: "cmp1827-empty-org", name: "CMP1827大会なし組織（テスト）" };
  PUBLIC_ORG.id = await ensureOrg(PUBLIC_ORG.slug, PUBLIC_ORG.name, "PUBLIC");
  PRIVATE_ORG.id = await ensureOrg(PRIVATE_ORG.slug, PRIVATE_ORG.name, "PRIVATE");
  EMPTY_ORG.id = await ensureOrg(EMPTY_ORG.slug, EMPTY_ORG.name, "PUBLIC");
  // 公開組織の条件を一つだけ欠く組織（ensureOrg は archived_at・deleted_at を消すので、欠く条件は後から入れる）
  const ARCHIVED_ORG = { slug: "cmp1827-archived-org", name: "CMP1827アーカイブ済み組織（テスト）" };
  const PROVISIONED_ORG = { slug: "cmp1827-provisioned-org", name: "CMP1827承諾前組織（テスト）" };
  const DELETED_ORG = { slug: "cmp1827-deleted-org", name: "CMP1827削除済み組織（テスト）" };
  ARCHIVED_ORG.id = await ensureOrg(ARCHIVED_ORG.slug, ARCHIVED_ORG.name, "PUBLIC");
  PROVISIONED_ORG.id = await ensureOrg(PROVISIONED_ORG.slug, PROVISIONED_ORG.name, "PUBLIC");
  DELETED_ORG.id = await ensureOrg(DELETED_ORG.slug, DELETED_ORG.name, "PUBLIC");
  await conn.execute("UPDATE organizations SET lifecycle_status = 'ACTIVE' WHERE id IN (?,?,?,?,?,?)",
    [PUBLIC_ORG.id, PRIVATE_ORG.id, EMPTY_ORG.id, ARCHIVED_ORG.id, PROVISIONED_ORG.id, DELETED_ORG.id]);
  await conn.execute("UPDATE organizations SET archived_at = ? WHERE id = ?", [now, ARCHIVED_ORG.id]);
  await conn.execute("UPDATE organizations SET lifecycle_status = 'PROVISIONED' WHERE id = ?", [PROVISIONED_ORG.id]);
  await conn.execute("UPDATE organizations SET deleted_at = ? WHERE id = ?", [now, DELETED_ORG.id]);

  // 主催組織の管理者（e2e-admin）。ADMIN は user_roles、所属は memberships（seed-e2e-data.js の assignRole と同じ形）
  const ORG_ADMIN_EMAIL = "e2e-admin@test.mannschaft.local";
  const [[orgAdmin]] = await conn.execute("SELECT id FROM users WHERE email_lookup = ?", [await emailLookupForTest(conn, ORG_ADMIN_EMAIL)]);
  if (!orgAdmin) throw new Error("e2e-admin が無い。先に seed-e2e-data.js を流すこと");
  const ORG_ADMIN_ID = Number(orgAdmin.id);
  const [[adminRole]] = await conn.execute("SELECT id FROM roles WHERE name = 'ADMIN'");
  for (const orgId of [PUBLIC_ORG.id, PRIVATE_ORG.id]) {
    await conn.execute(
      `INSERT IGNORE INTO user_roles (user_id, role_id, team_id, organization_id, granted_by, created_at, updated_at)
       VALUES (?,?,NULL,?,?,?,?)`,
      [ORG_ADMIN_ID, Number(adminRole.id), orgId, CREATED_BY, now, now],
    );
    const [rows] = await conn.execute(
      "SELECT id FROM memberships WHERE user_id = ? AND scope_type = 'ORGANIZATION' AND scope_id = ? AND left_at IS NULL LIMIT 1",
      [ORG_ADMIN_ID, orgId]);
    if (rows.length === 0) {
      await conn.execute(
        `INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, invited_by, created_at, updated_at)
         VALUES (?,'ORGANIZATION',?,'MEMBER',?,?,?,?)`,
        [ORG_ADMIN_ID, orgId, now, CREATED_BY, now, now]);
    }
  }

  // ============================================================
  // 2. チーム
  // ============================================================
  async function ensureTeam(slug, name, visibility, memberOfOrgId) {
    const id = await ensure(
      "SELECT id FROM teams WHERE slug = ?", [slug],
      `INSERT INTO teams
        (slug, name, template, prefecture, city, visibility, supporter_enabled, version, created_at, updated_at)
       VALUES (?,?,'SPORTS','東京都','千代田区',?,1,1,?,?)`,
      [slug, name, visibility, now, now],
    );
    await conn.execute("UPDATE teams SET visibility = ?, archived_at = NULL, deleted_at = NULL WHERE id = ?", [visibility, id]);
    if (memberOfOrgId) {
      await conn.execute(
        `INSERT IGNORE INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at)
         VALUES (?,?,'ACTIVE',?,?)`,
        [id, memberOfOrgId, now, now],
      );
    }
    return id;
  }
  const TEAMS = {
    publicA: { slug: "cmp1827-team-public-a", name: "CMP1827公開チームA（テスト）" },
    publicB: { slug: "cmp1827-team-public-b", name: "CMP1827公開チームB（テスト）" },
    private: { slug: "cmp1827-team-private", name: "CMP1827非公開加盟チーム（テスト）" },
    outsider: { slug: "cmp1827-team-outsider", name: "CMP1827非加盟チーム（テスト）" },
  };
  TEAMS.publicA.id = await ensureTeam(TEAMS.publicA.slug, TEAMS.publicA.name, "PUBLIC", PUBLIC_ORG.id);
  TEAMS.publicB.id = await ensureTeam(TEAMS.publicB.slug, TEAMS.publicB.name, "PUBLIC", PUBLIC_ORG.id);
  TEAMS.private.id = await ensureTeam(TEAMS.private.slug, TEAMS.private.name, "MEMBERS_AND_ABOVE", PUBLIC_ORG.id);
  TEAMS.outsider.id = await ensureTeam(TEAMS.outsider.slug, TEAMS.outsider.name, "PUBLIC", null);

  // ============================================================
  // 3. 大会の部品
  // ============================================================
  async function ensureTournament(orgId, name, format, visibility, status) {
    const id = await ensure(
      "SELECT id FROM tournaments WHERE organization_id = ? AND name = ?", [orgId, name],
      `INSERT INTO tournaments
        (organization_id, name, format, season, start_date, end_date,
         win_points, draw_points, loss_points, has_draw, has_sets, has_extra_time, has_penalties,
         score_unit_label, league_round_type, knockout_legs, visibility, status,
         version, created_by, created_at, updated_at)
       VALUES (?,?,?,'2026','2026-04-01','2026-06-30',3,1,0,1,0,0,0,'点','SINGLE',1,?,?,0,?,?,?)`,
      [orgId, name, format, visibility, status, CREATED_BY, now, now],
    );
    await conn.execute("UPDATE tournaments SET format = ?, visibility = ?, status = ? WHERE id = ?", [format, visibility, status, id]);
    return id;
  }
  async function ensureDivision(tId, name, level) {
    return ensure(
      "SELECT id FROM tournament_divisions WHERE tournament_id = ? AND name = ?", [tId, name],
      `INSERT INTO tournament_divisions
        (tournament_id, name, level, promotion_slots, relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at)
       VALUES (?,?,?,0,0,0,0,?,?)`,
      [tId, name, level, now, now],
    );
  }
  async function ensureParticipant(divId, teamId, seed) {
    return ensure(
      "SELECT id FROM tournament_participants WHERE division_id = ? AND team_id = ?", [divId, teamId],
      // display_name は NULL（チームからの名前解決を通す。D-3）
      "INSERT INTO tournament_participants (division_id, team_id, seed, display_name, status, joined_at) VALUES (?,?,?,NULL,'ACTIVE',?)",
      [divId, teamId, seed, now],
    );
  }
  async function ensureMatchday(divId, number, name) {
    return ensure(
      "SELECT id FROM tournament_matchdays WHERE division_id = ? AND matchday_number = ?", [divId, number],
      "INSERT INTO tournament_matchdays (division_id, name, matchday_number, scheduled_date, status, created_at, updated_at) VALUES (?,?,?,NULL,'SCHEDULED',?,?)",
      [divId, name, number, now, now],
    );
  }
  async function ensureMatch(mdId, matchNumber, m) {
    const id = await ensure(
      "SELECT id FROM tournament_matches WHERE matchday_id = ? AND match_number = ?", [mdId, matchNumber],
      `INSERT INTO tournament_matches
        (matchday_id, home_participant_id, away_participant_id, match_number, scheduled_datetime,
         home_score, away_score, result, winner_participant_id, leg, version, status, created_at, updated_at)
       VALUES (?,?,?,?,?,?,?,?,?,1,0,?,?,?)`,
      [mdId, m.home ?? null, m.away ?? null, matchNumber, m.at ?? null,
       m.homeScore ?? null, m.awayScore ?? null, m.result ?? "PENDING", m.winner ?? null, m.status ?? "SCHEDULED", now, now],
    );
    return id;
  }
  async function link(matchId, nextId, slot) {
    await conn.execute("UPDATE tournament_matches SET next_match_id = ?, next_match_slot = ? WHERE id = ?", [nextId, slot, matchId]);
  }
  async function ensureStanding(divId, participantId, s) {
    await ensure(
      "SELECT id FROM tournament_standings WHERE division_id = ? AND participant_id = ?", [divId, participantId],
      `INSERT INTO tournament_standings
        (division_id, participant_id, \`rank\`, played, wins, draws, losses, score_for, score_against, score_difference,
         points, bonus_points, sets_won, sets_lost, form, last_calculated_at)
       VALUES (?,?,?,?,?,?,?,?,?,?,?,0,0,0,?,?)`,
      [divId, participantId, s.rank, s.played, s.wins, s.draws, s.losses, s.for, s.against, s.for - s.against, s.points, s.form, now],
    );
  }

  // ============================================================
  // 4. 公開組織の大会
  // ============================================================
  const T = {
    league: { name: "CMP1827公開リーグ（テスト）" },
    knockout: { name: "CMP1827公開トーナメント（テスト）" },
    groupKnockout: { name: "CMP1827公開グループ戦（テスト）" },
    private: { name: "CMP1827非公開大会（テスト）" },
    draft: { name: "CMP1827下書き大会（テスト）" },
    cancelled: { name: "CMP1827中止大会（テスト）" },
    privateOrg: { name: "CMP1827非公開組織の大会（テスト）" },
    archivedOrg: { name: "CMP1827アーカイブ済み組織の大会（テスト）" },
    provisionedOrg: { name: "CMP1827承諾前組織の大会（テスト）" },
    deletedOrg: { name: "CMP1827削除済み組織の大会（テスト）" },
  };

  // --- LEAGUE ---
  T.league.id = await ensureTournament(PUBLIC_ORG.id, T.league.name, "LEAGUE", "PUBLIC", "IN_PROGRESS");
  const div1 = await ensureDivision(T.league.id, "1部", 1);
  const div2 = await ensureDivision(T.league.id, "2部（未計算）", 2);
  const pA = await ensureParticipant(div1, TEAMS.publicA.id, 1);
  const pB = await ensureParticipant(div1, TEAMS.publicB.id, 2);
  const pPriv = await ensureParticipant(div1, TEAMS.private.id, 3);
  const pOut = await ensureParticipant(div1, TEAMS.outsider.id, 4);
  await ensureParticipant(div2, TEAMS.publicA.id, 1);
  await ensureParticipant(div2, TEAMS.publicB.id, 2);
  const md1 = await ensureMatchday(div1, 1, "第1節");
  await ensureMatch(md1, 1, { home: pA, away: pB, at: "2026-04-05 04:00:00", homeScore: 3, awayScore: 1, result: "HOME_WIN", winner: pA, status: "COMPLETED" });
  // 日時 null・スコア未入力
  await ensureMatch(md1, 2, { home: pPriv, away: pOut });
  await ensureStanding(div1, pA, { rank: 1, played: 1, wins: 1, draws: 0, losses: 0, for: 3, against: 1, points: 3, form: "W" });
  await ensureStanding(div1, pPriv, { rank: 2, played: 0, wins: 0, draws: 0, losses: 0, for: 0, against: 0, points: 0, form: null });
  await ensureStanding(div1, pOut, { rank: 3, played: 0, wins: 0, draws: 0, losses: 0, for: 0, against: 0, points: 0, form: null });
  await ensureStanding(div1, pB, { rank: 4, played: 1, wins: 0, draws: 0, losses: 1, for: 1, against: 3, points: 0, form: "L" });

  // --- KNOCKOUT ---
  T.knockout.id = await ensureTournament(PUBLIC_ORG.id, T.knockout.name, "KNOCKOUT", "PUBLIC", "IN_PROGRESS");
  const koDiv = await ensureDivision(T.knockout.id, "本戦", 1);
  const koA = await ensureParticipant(koDiv, TEAMS.publicA.id, 1);
  const koB = await ensureParticipant(koDiv, TEAMS.publicB.id, 2);
  const koC = await ensureParticipant(koDiv, TEAMS.private.id, 3);
  const koSemi = await ensureMatchday(koDiv, 1, "準決勝");
  const koFinal = await ensureMatchday(koDiv, 2, "決勝");
  const koM1 = await ensureMatch(koSemi, 1, { home: koA, away: koB, at: "2026-05-01 04:00:00", homeScore: 2, awayScore: 0, result: "HOME_WIN", winner: koA, status: "COMPLETED" });
  const koM2 = await ensureMatch(koSemi, 2, { home: koC, away: null, result: "BYE", winner: koC });
  const koM3 = await ensureMatch(koFinal, 1, { home: koA, away: koC });
  await link(koM1, koM3, "HOME");
  await link(koM2, koM3, "AWAY");

  // --- GROUP_KNOCKOUT ---
  T.groupKnockout.id = await ensureTournament(PUBLIC_ORG.id, T.groupKnockout.name, "GROUP_KNOCKOUT", "PUBLIC", "OPEN");
  const gkDiv = await ensureDivision(T.groupKnockout.id, "グループA", 1);
  const gkA = await ensureParticipant(gkDiv, TEAMS.publicA.id, 1);
  const gkB = await ensureParticipant(gkDiv, TEAMS.publicB.id, 2);
  const gkGroup = await ensureMatchday(gkDiv, 1, "グループ第1節");
  await ensureMatch(gkGroup, 1, { home: gkA, away: gkB, at: "2026-05-10 04:00:00", homeScore: 1, awayScore: 1, result: "DRAW", status: "COMPLETED" });
  await ensureStanding(gkDiv, gkA, { rank: 1, played: 1, wins: 0, draws: 1, losses: 0, for: 1, against: 1, points: 1, form: "D" });
  await ensureStanding(gkDiv, gkB, { rank: 2, played: 1, wins: 0, draws: 1, losses: 0, for: 1, against: 1, points: 1, form: "D" });
  // 旧版の seed が「グループA」に next_match を直書きして作った決勝トーナメントの節（節番号 2・3）を消す（この seed が作ったテスト専用データ）
  const [oldGkMds] = await conn.execute(
    "SELECT id FROM tournament_matchdays WHERE division_id = ? AND matchday_number IN (2, 3) ORDER BY matchday_number", [gkDiv]);
  for (const md of oldGkMds) {
    await conn.execute("DELETE FROM tournament_matches WHERE matchday_id = ?", [md.id]);
    await conn.execute("DELETE FROM tournament_matchdays WHERE id = ?", [md.id]);
  }
  // 決勝トーナメントの部門: BE の生成どおりリーグ形（next_match 無し）
  const gkKoDiv = await ensureDivision(T.groupKnockout.id, "決勝トーナメント", 2);
  const gkKoA = await ensureParticipant(gkKoDiv, TEAMS.publicA.id, 1);
  const gkKoB = await ensureParticipant(gkKoDiv, TEAMS.publicB.id, 2);
  const gkKoMd = await ensureMatchday(gkKoDiv, 1, "第1節");
  await ensureMatch(gkKoMd, 1, { home: gkKoA, away: gkKoB });

  // --- 公開されない大会 ---
  T.private.id = await ensureTournament(PUBLIC_ORG.id, T.private.name, "LEAGUE", "MEMBERS_AND_ABOVE", "IN_PROGRESS");
  T.draft.id = await ensureTournament(PUBLIC_ORG.id, T.draft.name, "LEAGUE", "PUBLIC", "DRAFT");
  T.cancelled.id = await ensureTournament(PUBLIC_ORG.id, T.cancelled.name, "LEAGUE", "PUBLIC", "CANCELLED");
  T.privateOrg.id = await ensureTournament(PRIVATE_ORG.id, T.privateOrg.name, "LEAGUE", "PUBLIC", "IN_PROGRESS");
  await ensureDivision(T.privateOrg.id, "1部", 1);
  T.archivedOrg.id = await ensureTournament(ARCHIVED_ORG.id, T.archivedOrg.name, "LEAGUE", "PUBLIC", "IN_PROGRESS");
  T.provisionedOrg.id = await ensureTournament(PROVISIONED_ORG.id, T.provisionedOrg.name, "LEAGUE", "PUBLIC", "IN_PROGRESS");
  T.deletedOrg.id = await ensureTournament(DELETED_ORG.id, T.deletedOrg.name, "LEAGUE", "PUBLIC", "IN_PROGRESS");
  for (const t of [T.archivedOrg, T.provisionedOrg, T.deletedOrg]) await ensureDivision(t.id, "1部", 1);

  // ============================================================
  // 5. サマリー
  // ============================================================
  const summary = {
    orgs: {
      public: PUBLIC_ORG, private: PRIVATE_ORG, empty: EMPTY_ORG,
      archived: ARCHIVED_ORG, provisioned: PROVISIONED_ORG, deleted: DELETED_ORG,
    },
    orgAdmin: { userId: ORG_ADMIN_ID, email: ORG_ADMIN_EMAIL },
    teams: TEAMS,
    tournaments: T,
    divisions: { league1: div1, league2Uncomputed: div2, knockout: koDiv, groupKnockout: gkDiv, groupKnockoutFinal: gkKoDiv },
  };
  const out = __dirname + "/cmp-261216-1827-seed-summary.json";
  fs.writeFileSync(out, JSON.stringify(summary, null, 2));
  console.log("CMP-261216-1827 seed complete:", JSON.stringify(summary));
  console.log(`Summary written to: ${out}`);
  await conn.end();
})().catch((e) => {
  console.error("FATAL:", e.message, e.sql || "");
  process.exit(1);
});
