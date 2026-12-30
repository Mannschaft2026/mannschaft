// npm audit の high/critical ゲート（方針 docs/security/04_dependency_and_supply_chain.md §4）。
// 個別除外は tar の high 19 件（CMP-261202-1157、マスター承認 2026-12-02。2026-12-03 に新規3件、2026-12-05 に新規1件、2026-12-08 に新規2件を同期限で追加、いずれもマスター承認）。期限付き（2027-01-14T00:00:00Z に失効。2027-01-13 UTC 末日まで有効）。
// 2026-12-16 マスター承認で 2026-12-30 まで延長。上流（node-pre-gyp 2.0.3 / @vercel/nft 1.11.23）は 2026-12-16 時点で tar 7 系のまま。除外の対象は増やしていない。
// 2026-12-30 マスター承認で 2027-01-13 まで再延長。上流（node-pre-gyp 2.0.3 / @vercel/nft 1.11.23）は 2026-12-30 時点でも tar 7 系のまま。除外の対象は増やしていない。
// 修正版は tar 8.x のみで、@mapbox/node-pre-gyp の宣言範囲 ^7.4.0 の外。nuxt→@nuxt/nitro-server→nitropack→@vercel/nft 経由のビルド時のみの依存。上流更新待ちの最後の手段。
// 除外は GHSA 単位・期限付きで定義し、方針文書 §4.3 に理由を残すこと。修正版が出たら撤去する。
import { execSync } from 'node:child_process'
import { pathToFileURL } from 'node:url'

// 判定は now < 失効時刻。2027-01-14 の開始時点で失効する。期限切れ後は除外が無効になり CI が落ちる（放置防止）。
export const EXEMPTION_EXPIRES_AT = Date.parse('2027-01-14T00:00:00Z')
export const EXEMPT_ADVISORY_URLS = new Set(
  ['mhqm-9wj8-w7r4', 'jmj2-9c5q-vw73', 'hqgx-p3r3-2cfg', 'gvrf-jx37-rjv5', '4pf9-5fpx-xmr6', '3wwj-8j6r-q339',
    'wpwg-r92p-fjjh', 'rgjp-p5j7-w36x', 'qv2w-fc3h-pm27', 'mpg7-vg3p-wc3m', 'ffhw-4r4q-5cwv', '7c32-79xj-j3jp', 'ph3c-p786-j4rp',
    'p96f-8xj2-g85p', 'xm6h-2993-3ch9', '9hmx-4f52-v64x', '9239-v992-p74f',
    '5qxq-cgm8-6j7r', '343g-5v7x-x325'].map(
    (id) => `https://github.com/advisories/GHSA-${id}`,
  ),
)
const SEVERITY_RANK = { info: 0, low: 1, moderate: 2, high: 3, critical: 4 }
const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value)
const validSeverity = (value) => Object.hasOwn(SEVERITY_RANK, value)

// npm の終了状態も検証する。通信失敗の stdout が JSON でも成功扱いしない。
export function checkAudit(raw, status, now = Date.now()) {
  if (![0, 1].includes(status)) throw new Error(`npm audit の取得失敗: exit ${status}`)
  const report = JSON.parse(raw)
  if (
    !isObject(report) ||
    Object.hasOwn(report, 'error') ||
    report.auditReportVersion !== 2 ||
    !isObject(report.vulnerabilities) ||
    !isObject(report.metadata?.vulnerabilities)
  ) {
    throw new Error('npm audit のレポートが不正、または取得失敗')
  }
  const vulnerabilities = report.vulnerabilities
  const counts = {
    info: 0,
    low: 0,
    moderate: 0,
    high: 0,
    critical: 0,
    total: 0,
  }
  for (const [name, entry] of Object.entries(vulnerabilities)) {
    if (
      !isObject(entry) ||
      entry.name !== name ||
      !validSeverity(entry.severity) ||
      !Array.isArray(entry.via) ||
      entry.via.length === 0 ||
      !Array.isArray(entry.nodes) ||
      entry.nodes.length === 0 ||
      !entry.nodes.every((node) => typeof node === 'string' && node.length > 0)
    ) {
      throw new Error(`npm audit の依存情報が不正: ${name}`)
    }
    counts[entry.severity]++
    counts.total++
    for (const via of entry.via) {
      if (typeof via === 'string') {
        if (!Object.hasOwn(vulnerabilities, via)) throw new Error(`参照先がない: ${name} → ${via}`)
      } else if (
        !isObject(via) ||
        !validSeverity(via.severity) ||
        typeof via.name !== 'string' ||
        typeof via.url !== 'string' ||
        typeof via.range !== 'string'
      ) {
        throw new Error(`npm audit の advisory が不正: ${name}`)
      }
    }
  }
  for (const [severity, count] of Object.entries(counts)) {
    if (report.metadata.vulnerabilities[severity] !== count) {
      throw new Error(`npm audit の集計と依存情報が不一致: ${severity}`)
    }
  }
  if (status !== (counts.high + counts.critical > 0 ? 1 : 0)) {
    throw new Error('npm audit の終了状態と high/critical 集計が不一致')
  }

  const collectAdvisories = (name, visited = new Set()) => {
    // npm の実レポートには Nuxt と builder 等の循環がある。全参照の検証は上で済ませる。
    if (visited.has(name)) return []
    visited.add(name)
    return vulnerabilities[name].via.flatMap((via) =>
      typeof via === 'string' ? collectAdvisories(via, visited) : [via],
    )
  }
  for (const [name, entry] of Object.entries(vulnerabilities)) {
    // metavuln参照先の全severity一致はnpm JSONが保証しない。直接advisoryは過小報告を拒否する。
    const advisories = collectAdvisories(name)
    if (
      entry.via.some(
        (via) =>
          typeof via !== 'string' && SEVERITY_RANK[entry.severity] < SEVERITY_RANK[via.severity],
      )
    ) {
      throw new Error(`npm audit の依存と到達 advisory の深刻度が不一致: ${name}`)
    }
    // 報告entryがlow/moderateでも、到達するhigh/criticalは例外なく拒否する。
    const exemptionActive = now < EXEMPTION_EXPIRES_AT
    const high = advisories.filter(
      (via) =>
        SEVERITY_RANK[via.severity] >= SEVERITY_RANK.high &&
        !(exemptionActive && EXEMPT_ADVISORY_URLS.has(via.url)),
    )
    // high entry が通れるのは、期限内で、除外対象 GHSA の high 以上 advisory が実在し、
    // かつ除外対象以外の high/critical が無い場合だけ。
    const reachesExempt = advisories.some(
      (via) =>
        SEVERITY_RANK[via.severity] >= SEVERITY_RANK.high && EXEMPT_ADVISORY_URLS.has(via.url),
    )
    const onlyExempt = exemptionActive && reachesExempt && high.length === 0
    if (entry.severity === 'critical' || high.length > 0 || (entry.severity === 'high' && !onlyExempt)) {
      throw new Error(`許可されない脆弱性: ${entry.severity} ${name}`)
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    let raw
    let status = 0
    try {
      raw = execSync('npm audit --json --audit-level=high', {
        encoding: 'utf8',
        maxBuffer: 64 * 1024 * 1024,
      })
    } catch (error) {
      raw = error.stdout
      status = error.status
    }
    checkAudit(raw, status)
    console.log('npm audit: high/critical は0件')
  } catch (error) {
    console.error(error.message)
    process.exitCode = 1
  }
}
