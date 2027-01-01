/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 権限グループの内容を出すすべての箇所で、ファイル共有の名前を出すかは表示版と開閉から
 * 1 か所で決める。描画する箇所は `view` を渡す（渡し忘れは静的検査で落とす）。
 */
import { readdirSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import PermissionGroupContent from '~/components/team/PermissionGroupContent.vue'

const files = (dir: string): string[] => readdirSync(dir, { withFileTypes: true }).flatMap(entry =>
  entry.isDirectory() ? files(join(dir, entry.name)) : entry.name.endsWith('.vue') ? [join(dir, entry.name)] : [])
const uses = files(resolve(process.cwd(), 'app'))
  .flatMap(file => [...readFileSync(file, 'utf8').matchAll(/<PermissionGroupContent\b[\s\S]*?\/>/g)]
    .map(match => [file.slice(file.indexOf('app/')), match[0]] as const))

describe('PermissionGroupContent を描画する箇所は view を渡す', () => {
  it('描画する箇所がある', () => {
    expect(uses.length).toBeGreaterThanOrEqual(3)
  })
  it.each(uses)('%s', (_, tag) => {
    expect(tag).toMatch(/\s:view="/)
  })
})

describe('ファイル共有の名前', () => {
  const group = { id: 1, name: 'g', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES', 'MANAGE_FILES'] }
  it.each([
    ['open', 'OPEN', true],
    ['open', 'CLOSED', false],
    ['open', null, false],
    ['closed', 'OPEN', false],
    ['unknown', 'OPEN', false],
  ] as const)('開閉 %s × 表示版 %s → 出す=%s', async (state, view, shown) => {
    useFeatureFlagStore().closureState = state
    const w = await mountSuspended(PermissionGroupContent, { props: { group, view } })
    expect(w.text().includes(useNuxtApp().$i18n.t('teamAffiliations.permission_names.MANAGE_FILES'))).toBe(shown)
    expect(w.find('[data-testid="pg-content-hidden-1"]').exists()).toBe(!shown)
  })
})
