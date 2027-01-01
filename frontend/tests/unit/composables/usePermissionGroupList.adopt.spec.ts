/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 応答を反映する直前（`await` の直後）に、同期的に失効を確かめる。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { effectScope } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'

describe('usePermissionGroupList: 取得の確認の後、続きが走るまでに失効した応答は反映しない', () => {
  it.each(['後続の取得', '画面の破棄'] as const)('%s', async (how) => {
    const scope = effectScope()
    let list!: ReturnType<typeof usePermissionGroupList<{ id: number }>>
    let calls = 0
    /** 取得の整合の確認（表示版の 2 回目の参照）の直後に失効させる。 */
    let lapse: (() => void) | null = null
    const fetcher = vi.fn(async () => {
      const call = ++calls
      if (call > 1) await new Promise<void>(() => {})
      let reads = 0
      return {
        get view() {
          if (++reads === 2 && lapse) {
            queueMicrotask(lapse)
            lapse = null
          }
          return null
        },
        data: { data: [{ id: call }] },
      }
    })
    scope.run(() => {
      list = usePermissionGroupList<{ id: number }>(fetcher, () => true, () => [])
    })
    lapse = () => {
      if (how === '後続の取得') void list.load()
      else scope.stop()
    }
    void list.load()
    await flushPromises()
    expect(lapse).toBeNull()
    expect(list.groups.value).toEqual([])
    expect(list.generation.value).toBe(0)
    scope.stop()
  })
})

/*
 * 静的検査: `await` の後で画面の状態を書き換える前に、失効の確認がある。
 */
describe('静的検査: await の後の書き換え', () => {
  const WRITE = /(\b\w+\.value\s*=[^=]|\bconfirmAdopted\(|\bconsent\.(initial|agree|confirm|forget)\()/
  const CHECK = /superseded|isSuperseded|isLapsed\(|requestSeq\b.*(!==|===)|(!==|===)\s*requestSeq|isCurrent\(\)|isSameScope\(\)|disposed|LAPSED|return load\(/
  it.each([
    'app/composables/usePermissionGroupList.ts',
    'app/components/team/TeamMemberPermissionGroupsDialog.vue',
    'app/components/team/TeamPermissionGroupFormDialog.vue',
    'app/pages/admin/permission-groups.vue',
    'app/pages/teams/[slug]/permission-groups.vue',
    'app/pages/organizations/[slug]/permission-groups.vue',
  ])('%s', (file) => {
    const lines = readFileSync(resolve(process.cwd(), file), 'utf8').split('\n')
    const unchecked: string[] = []
    lines.forEach((line, start) => {
      const found = line.match(/^(\s*)(?:export )?async function (\w+)/)
      if (!found) return
      const [, indent, fn] = found
      const end = lines.findIndex((other, at) => at > start && other === `${indent}}`)
      expect(end, fn).toBeGreaterThan(start)
      let pending = false
      for (const body of lines.slice(start + 1, end)) {
        if (/^\s*(\/\/|\/?\*)/.test(body)) continue
        if (pending && CHECK.test(body)) pending = false
        if (pending && WRITE.test(body)) unchecked.push(`${fn}: ${body.trim()}`)
        // `run` に渡すコールバックは await の引数で、呼ぶかどうかは `run` が失効を確かめて決める。
        if (/\bawait (whileSaving|writes\.run)\(/.test(body)) pending = false
        else if (/\bawait\b/.test(body)) pending = true
      }
    })
    expect(unchecked).toEqual([])
  })
})
