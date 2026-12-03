import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import CommitteesPage from '~/pages/organizations/[slug]/committees.vue'

/**
 * CMP-261126-1101 受け入れテスト（試練）: 委員会の設立フォームで、非委員に見せる項目を選ぶ。
 *
 * 委員会ごとに、名前以外の4項目（状態・活動期間・目的タグ・説明文）を非委員に見せるかを選べる。
 * 既定は名前だけ（4つとも未選択）。公開範囲が NAME_AND_PURPOSE のときは目的タグと説明文を常に見せるため、
 * その2つは「オンのまま変えられない」表示にする。
 *
 * 一覧では、BE が非委員に返さなかった項目（状態・人数など）を欄ごと出さない（「—」や undefined を出さない）。
 *
 * 実装役への data-testid 契約（チェックボックスはネイティブ input か、input を内包する部品）:
 *   committee-create-disclose-status / -period / -purpose-tag / -description … 設立ダイアログの4項目
 * 送信本文のキー: discloseStatus / disclosePeriod / disclosePurposeTag / discloseDescription（BE と同名）
 *
 * 検証観点:
 *   CDC-001 4項目が既定で未選択（名前だけ）で、そのまま送ると4つとも false が本文に入る
 *   CDC-002 状態と期間を選んで送ると、その2つだけ true が本文に入る
 *   CDC-003 公開範囲 NAME_AND_PURPOSE では目的タグと説明文がオン固定（disabled）で、状態・期間は選べる
 *   CDC-004 一覧で非委員向けの縮小行（名前だけ）に状態タグ・人数を出さない
 */

const listCommittees = vi.fn()
const createCommittee = vi.fn()
const getMembers = vi.fn()
const handleApiError = vi.fn()
const getFieldErrors = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' } }))
mockNuxtImport('useCommitteeApi', () => () => ({ listCommittees, createCommittee }))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError, getFieldErrors }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(true), loadPermissions: vi.fn(async () => {}) }))

const members = [
  { userId: 1, displayName: '自分', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
]
const emptyList = { data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } }
const membersPage = { data: members, meta: { page: 0, size: 100, total: 1, totalPages: 1 } }

const DISCLOSE_IDS = ['status', 'period', 'purpose-tag', 'description'] as const

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await new Promise((r) => setTimeout(r, 0))
}

async function openDialog() {
  const wrapper = await mountSuspended(CommitteesPage)
  await flush()
  await wrapper.find('[data-testid="committee-create-open"]').trigger('click')
  await flush()
  return wrapper
}

/** data-testid の要素がネイティブ input ならそれを、部品ならその中の input を返す。 */
function checkbox(testid: string): HTMLInputElement {
  const el = document.body.querySelector(`[data-testid="${testid}"]`)
  expect(el, `${testid} が描画されている`).toBeTruthy()
  const input = el!.matches('input') ? (el as HTMLInputElement) : el!.querySelector('input')
  expect(input, `${testid} はチェックできる input を持つ`).toBeTruthy()
  return input as HTMLInputElement
}

async function fillName(value: string) {
  const input = document.body.querySelector('[data-testid="committee-create-name"]') as HTMLInputElement
  input.value = value
  input.dispatchEvent(new Event('input', { bubbles: true }))
  await flush()
}

function submit() {
  (document.body.querySelector('[data-testid="committee-create-submit"]') as HTMLButtonElement).click()
}

function selectVisibility(wrapper: Awaited<ReturnType<typeof openDialog>>, value: string) {
  const select = wrapper.findAllComponents({ name: 'Select' }).find((c) => {
    const options = c.props('options') as Array<{ value: string }> | undefined
    return options?.some((o) => o.value === 'NAME_AND_PURPOSE')
  })
  expect(select, '公開範囲の選択欄').toBeTruthy()
  select!.vm.$emit('update:modelValue', value)
}

beforeAll(async () => {
  listCommittees.mockResolvedValue(emptyList)
  getMembers.mockResolvedValue(membersPage)
  const warmup = await mountSuspended(CommitteesPage)
  warmup.unmount()
})

beforeEach(() => {
  listCommittees.mockReset().mockResolvedValue(emptyList)
  createCommittee.mockReset().mockResolvedValue({ data: {} })
  getMembers.mockReset().mockResolvedValue(membersPage)
  handleApiError.mockReset()
  getFieldErrors.mockReset().mockReturnValue({})
  useAuthStore().$patch({ user: { id: 1 } as never })
  document.body.innerHTML = ''
})

describe('CMP-261126-1101 委員会設立フォームの開示項目（pages/organizations/[slug]/committees.vue）', () => {
  it('CDC-001: 4項目は既定で未選択で、そのまま送ると4つとも false が本文に入る', async () => {
    await openDialog()
    for (const id of DISCLOSE_IDS) {
      const input = checkbox(`committee-create-disclose-${id}`)
      expect(input.checked, `${id} は既定で未選択`).toBe(false)
      expect(input.disabled, `${id} は NAME_ONLY で選べる`).toBe(false)
    }
    await fillName('総務委員会')
    submit()
    await flush()
    expect(createCommittee).toHaveBeenCalledTimes(1)
    expect(createCommittee.mock.calls[0]![1]).toMatchObject({
      visibilityToOrg: 'NAME_ONLY',
      discloseStatus: false,
      disclosePeriod: false,
      disclosePurposeTag: false,
      discloseDescription: false,
    })
  })

  it('CDC-002: 状態と期間を選んで送ると、その2つだけ true が本文に入る', async () => {
    await openDialog()
    checkbox('committee-create-disclose-status').click()
    checkbox('committee-create-disclose-period').click()
    await flush()
    expect(checkbox('committee-create-disclose-status').checked).toBe(true)
    expect(checkbox('committee-create-disclose-period').checked).toBe(true)
    await fillName('大会実行委員会')
    submit()
    await flush()
    expect(createCommittee.mock.calls[0]![1]).toMatchObject({
      discloseStatus: true,
      disclosePeriod: true,
      disclosePurposeTag: false,
      discloseDescription: false,
    })
  })

  it('CDC-003: NAME_AND_PURPOSE では目的タグと説明文がオン固定で、状態と期間は選べる', async () => {
    const wrapper = await openDialog()
    selectVisibility(wrapper, 'NAME_AND_PURPOSE')
    await flush()
    for (const id of ['purpose-tag', 'description']) {
      const input = checkbox(`committee-create-disclose-${id}`)
      expect(input.checked, `${id} は常にオン`).toBe(true)
      expect(input.disabled, `${id} は変更できない`).toBe(true)
    }
    for (const id of ['status', 'period']) {
      expect(checkbox(`committee-create-disclose-${id}`).disabled, `${id} は選べる`).toBe(false)
    }
    await fillName('選挙管理委員会')
    submit()
    await flush()
    expect(createCommittee.mock.calls[0]![1]).toMatchObject({
      visibilityToOrg: 'NAME_AND_PURPOSE',
      discloseStatus: false,
      disclosePeriod: false,
    })
  })

  it('CDC-004: 一覧の縮小行（名前だけ）に状態タグや人数を出さない', async () => {
    listCommittees.mockResolvedValue({
      data: [{ viewLevel: 'LIMITED', id: 7, organizationId: 100, name: '名前だけ委員会' }],
      meta: { page: 0, size: 20, total: 1, totalPages: 1 },
    })
    const wrapper = await mountSuspended(CommitteesPage)
    await flush()
    expect(wrapper.text()).toContain('名前だけ委員会')
    expect(wrapper.text()).not.toContain('undefined')
    expect(wrapper.text()).not.toContain('—')
    expect(wrapper.findAllComponents({ name: 'Tag' })).toHaveLength(0)
    expect(wrapper.find('.pi-users').exists(), '人数の欄を出さない').toBe(false)
  })
})
