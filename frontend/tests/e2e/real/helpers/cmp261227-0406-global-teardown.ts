import { api, readWorld, writeWorld } from './cmp261227-0406-world'

/** 作ったものを逆順に消す。消せなかったものは記録に残して知らせる（隠さない）。 */
export default async function globalTeardown(): Promise<void> {
  const world = readWorld()
  const remaining: typeof world.cleanup = []
  for (const item of [...world.cleanup].reverse()) {
    const result = await api(item.who, 'DELETE', item.url)
    if (![200, 204, 404].includes(result.status)) {
      console.log(`[0406] 後始末に失敗: ${item.label} ${item.url} -> ${result.status} ${JSON.stringify(result.data)}`)
      remaining.unshift(item)
    }
  }
  console.log(`[0406] 後始末: ${world.cleanup.length - remaining.length}/${world.cleanup.length} 件を削除`)
  writeWorld({ ...world, cleanup: remaining })
}
