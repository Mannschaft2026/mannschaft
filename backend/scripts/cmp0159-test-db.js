// 専用 DB を明示し、ローカル接続だけを許す。
function assertTestDb() {
  const host = process.env.E2E_DB_HOST ?? "127.0.0.1";
  const name = process.env.E2E_DB_NAME ?? "";
  if (!["127.0.0.1", "localhost", "::1"].includes(host) || !/^[a-zA-Z0-9_]*e2e[a-zA-Z0-9_]*$/i.test(name)) {
    throw new Error("ローカル専用 E2E DB 名を E2E_DB_NAME に明示してください");
  }
}
module.exports = { assertTestDb };
