/**
 * F06.4.1 §2.2 / AC-76: 活動画面のヘッダーの導線。
 * 所属者には「頑張りの共有履歴」（/teams/{slug}/effort-records）を出し、
 * 活動テンプレートへのリンク（#actions）は ADMIN・DEPUTY_ADMIN だけに出す。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ActivitiesPage from '~/pages/teams/[slug]/activities.vue'

vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const m = await vi.hoisted(async () => {
  const { ref } = await import('vue')
  return { isMember: ref(false), isAdminOrDeputy: ref(false) }
})
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'tigers' }, path: '/teams/tigers/activities', query: {} }))
mockNuxtImport('useRoleAccess', () => () => ({ isMember: m.isMember, isAdminOrDeputy: m.isAdminOrDeputy, loadPermissions: vi.fn() }))

async function mountPage() {
  const w = await mountSuspended(ActivitiesPage, {
    global: { stubs: { ActivityRecordList: true, ActivityGuideModal: true } },
  })
  await flushPromises()
  return w
}

const hrefs = (w: Awaited<ReturnType<typeof mountPage>>) => w.findAll('a').map((a) => a.attributes('href'))

describe('/teams/{slug}/activities のヘッダーの導線', () => {
  beforeEach(() => {
    m.isMember.value = false
    m.isAdminOrDeputy.value = false
  })

  it('MEMBER には頑張りの共有履歴へのリンクだけを出し、活動テンプレートへのリンクは出さない', async () => {
    m.isMember.value = true
    const w = await mountPage()
    expect(w.find('[data-testid="activities-effort-link"]').attributes('href')).toBe('/teams/tigers/effort-records')
    expect(hrefs(w)).not.toContain('/teams/tigers/activity-templates')
  })

  it('ADMIN・DEPUTY_ADMIN（所属者）には両方のリンクを出す', async () => {
    m.isMember.value = true
    m.isAdminOrDeputy.value = true
    const w = await mountPage()
    expect(hrefs(w)).toContain('/teams/tigers/effort-records')
    expect(hrefs(w)).toContain('/teams/tigers/activity-templates')
  })

  it('非所属にはどちらのリンクも出さない', async () => {
    const w = await mountPage()
    expect(w.find('[data-testid="activities-effort-link"]').exists()).toBe(false)
    expect(hrefs(w)).not.toContain('/teams/tigers/activity-templates')
  })
})
