// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const read = (rel: string) =>
  readFileSync(resolve(process.cwd(), rel), 'utf8')
    .replace(/\r\n/g, '\n')
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/^\s*\/\/.*$/gm, '')

/**
 * 通報画面の /admin/reports 一本化（CMP-260924-0011）。AC1・AC2・AC7 の試練。
 * 旧 /admin/moderation は転送ページ、入口は /admin/reports を指す。
 */
describe('AC1 入口のリンク先が /admin/reports', () => {
  it('システム管理クイックリンクの通報・モデレーション', () => {
    const src = read('app/components/system-admin/SystemAdminQuickLinks.vue')
    expect(src).toMatch(/quickLinks\.moderation'\),\s*icon: 'pi pi-shield',\s*to: '\/admin\/reports'/)
    expect(src).not.toContain('/admin/moderation')
  })

  it('管理ダッシュボードの「通報・モデレーション管理へ」', () => {
    const src = read('app/pages/admin/dashboard.vue')
    expect(src).toContain('<NuxtLink to="/admin/reports">')
    expect(src).not.toContain('/admin/moderation')
  })
})

describe('AC2 旧 URL /admin/moderation は未対応で絞った /admin/reports へ replace 転送', () => {
  const src = read('app/pages/admin/moderation.vue')

  it('replace で転送する（履歴を汚さず「戻る」で無限ループしない）', () => {
    expect(src).toContain("navigateTo({ path: '/admin/reports', query: { status: 'PENDING' } }, { replace: true })")
  })

  it('旧一覧の死んだ実装（status Select・旧 API）を持たない', () => {
    expect(src).not.toContain('getReports')
    expect(src).not.toContain('<Select')
    expect(src).not.toContain('useModerationApi')
  })
})

describe('AC7 認可: 旧 URL も新 URL も auth → system-admin の順で弾く', () => {
  for (const page of ['app/pages/admin/moderation.vue', 'app/pages/admin/reports.vue']) {
    it(`${page} は SYSTEM_ADMIN 以外を middleware で遮断する`, () => {
      expect(read(page)).toContain("definePageMeta({ middleware: ['auth', 'system-admin'] })")
    })
  }
})

describe('ゲート整理', () => {
  it('FEATURE_MODERATION_INCIDENT_ENABLED の対象から /admin/moderation を外す（OFF でも通報対応は開ける）', () => {
    // glob（/organizations/*/incidents）が /* ... */ に見えるため、コメント除去を通さず生で読む。
    const src = readFileSync(resolve(process.cwd(), 'app/constants/featureGates.ts'), 'utf8')
    const block = /FEATURE_MODERATION_INCIDENT_ENABLED: \[([\s\S]*?)\]/.exec(src)?.[1] ?? ''
    expect(block).not.toContain('/admin/moderation')
    expect(block).not.toContain('/admin/reports')
    expect(block).toContain('/system-admin/incident-banners') // 他のパスは維持
  })
})

describe('AC8 /admin/reports は ?status= を初期値に読む', () => {
  it('route.query.status をそのまま useAdminReports の初期値へ渡す（検証は parseStatusQuery）', () => {
    const src = read('app/pages/admin/reports.vue')
    expect(src).toContain('useAdminReports({ initialStatus: route.query.status })')
    expect(src).toContain('@unhide-content="unhideContent"')
  })
})
