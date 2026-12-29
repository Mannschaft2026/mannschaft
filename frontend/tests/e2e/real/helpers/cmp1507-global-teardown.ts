import { apiAs, readAssets, writeAssets, type AssetRecord } from './n1p1-world'
import { CMP1507_ASSET_FILE } from './cmp1507-global-setup'

/** CMP-261105-1507専用の後始末。N1P1台帳を触らない。 */
export default async function globalTeardown(): Promise<void> {
  if (process.env.N1P1_KEEP_WORLD === '1') return
  const records = readAssets(CMP1507_ASSET_FILE)
  const remaining: AssetRecord[] = []
  for (const record of [...records].reverse()) {
    const result = await apiAs(record.owner, 'DELETE', record.path)
    console.log(`[cmp1507] cleanup ${record.label} -> ${result.status}`)
    if (result.status !== 204 && result.status !== 404) remaining.unshift(record)
  }
  writeAssets(remaining, CMP1507_ASSET_FILE)
  if (remaining.length) throw new Error(`CMP-1507後始末に失敗した前提データが ${remaining.length} 件残っている`)
}
