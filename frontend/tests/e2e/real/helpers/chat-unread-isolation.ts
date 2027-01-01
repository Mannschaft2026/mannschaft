/** 共有既定値を持つ n1p1-world を使う前に、今回専用の接続指定を必須にする。 */
export function assertChatUnreadIsolation(): void {
  if (process.env.CHAT_UNREAD_ISOLATED !== '1') {
    throw new Error('CHAT_UNREAD_ISOLATED=1 と専用 BE/FE/DB/Valkey の明示指定が必要です')
  }
  for (const key of ['API_BASE_URL', 'BASE_URL']) {
    const raw = process.env[key]
    if (!raw) throw new Error(`${key} は省略できません`)
    const url = new URL(raw)
    if (url.protocol !== 'http:' || !['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname)
      || !url.port || Number(url.port) < 1024 || ['8080', '8081', '3000', '3001', '3017'].includes(url.port)
      || url.username || url.password || url.pathname !== '/' || url.search || url.hash) {
      throw new Error(`${key} は共有ポート以外の loopback HTTP origin に限定します`)
    }
  }
  if (new URL(process.env.API_BASE_URL!).port === new URL(process.env.BASE_URL!).port) {
    throw new Error('BE と FE は別の専用ポートにしてください')
  }
  const dedicatedNames = {
    N1P1_MYSQL_CONTAINER: /^chat-unread-mysql(?:-[a-z0-9-]+)?$/,
    N1P1_MYSQL_DATABASE: /^chat_unread_e2e(?:_[a-z0-9_]+)?$/,
    N1P1_VALKEY_CONTAINER: /^chat-unread-valkey(?:-[a-z0-9-]+)?$/,
    N1P1_VALKEY_DB: /^(?:[1-9]|1[0-5])$/,
  }
  for (const [key, pattern] of Object.entries(dedicatedNames)) {
    if (!pattern.test(process.env[key] ?? '')) throw new Error(`${key} にチャット未読試験専用の値を指定してください`)
  }
}
