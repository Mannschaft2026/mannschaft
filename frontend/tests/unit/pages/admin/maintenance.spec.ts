import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { Select } from '#components'
import MaintenancePage from '~/pages/admin/maintenance.vue'
import { MAINTENANCE_MODES, MAINTENANCE_STATUSES } from '~/types/system-admin'

/** 運営のメンテナンス予定（CMP-261224-1533）。 */
type Confirmation = { message: string; accept: () => void; reject?: () => void }
const { api, success, showError, confirmation } = vi.hoisted(() => ({
  api: {
    getMaintenanceSchedules: vi.fn(),
    createMaintenanceSchedule: vi.fn(),
    updateMaintenanceSchedule: vi.fn(),
    deleteMaintenanceSchedule: vi.fn(),
    activateMaintenanceSchedule: vi.fn(),
    completeMaintenanceSchedule: vi.fn(),
    getMaintenanceMode: vi.fn(),
    updateMaintenanceMode: vi.fn(),
  },
  success: vi.fn(),
  showError: vi.fn(),
  confirmation: { current: null as unknown },
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ success, error: showError, info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({
  require: (options: Confirmation) => {
    confirmation.current = options
    // 「開始」の確認（CMP-261224-2207 AC-32。取り消しは maintenance-mode.spec.ts で見る）は、ここでは承諾して先へ進める
    if (!options.message.includes('取り消せません')) options.accept()
  },
}))

/** モード2つ・状態4つの訳（列挙の順）。 */
const LABELS = {
  ja: '読み取り専用|完全メンテナンス|予定|実施中|完了|キャンセル',
  en: 'Read-only|Full maintenance|Scheduled|In progress|Completed|Cancelled',
  zh: '只读|完全维护|已计划|进行中|已完成|已取消',
  ko: '읽기 전용|전체 유지보수|예정|진행 중|완료|취소됨',
  es: 'Solo lectura|Mantenimiento total|Programado|En curso|Completado|Cancelado',
  de: 'Nur Lesezugriff|Vollständige Wartung|Geplant|Läuft|Abgeschlossen|Abgebrochen',
}
/** モードの説明（列挙の順）。 */
const DESCRIPTIONS = {
  ja: ['利用者は閲覧だけでき、登録や変更はできません。', '利用者はサービスを使えません。運営の管理画面は、一部を除いて使えます。'],
  en: ['Users can view content but cannot add or change anything.', 'Users cannot use the service. Most system admin screens stay available.'],
  zh: ['用户只能浏览，无法新增或更改内容。', '用户无法使用服务。大部分系统管理页面仍可使用。'],
  ko: ['이용자는 열람만 할 수 있고 등록이나 변경은 할 수 없습니다.', '이용자는 서비스를 사용할 수 없습니다. 시스템 관리 화면은 일부를 제외하고 사용할 수 있습니다.'],
  es: ['Los usuarios pueden consultar el contenido, pero no añadir ni cambiar nada.', 'Los usuarios no pueden usar el servicio. La mayoría de las pantallas de administración del sistema siguen disponibles.'],
  de: ['Nutzer können Inhalte ansehen, aber nichts hinzufügen oder ändern.', 'Nutzer können den Dienst nicht verwenden. Die meisten Seiten der Systemverwaltung bleiben verfügbar.'],
}
const BASE = {
  id: 1, title: '定期メンテナンス', message: '本文', mode: 'READ_ONLY', status: 'SCHEDULED',
  startsAt: '2026-12-24T10:00:00+09:00', endsAt: '2026-12-24T12:00:00+09:00',
}

const input = (id: string) => document.querySelector<HTMLInputElement>(`#${id}`)!
const errorText = (id: string) => document.querySelector(`#${id}-error`)?.textContent?.trim()

async function fill(values: Record<string, string>) {
  for (const [id, value] of Object.entries(values)) {
    input(id).value = value
    input(id).dispatchEvent(new Event('input', { bubbles: true }))
  }
  await flushPromises()
}

function dialogButton(label: string) {
  return [...document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')]
    .find((b) => b.textContent?.trim() === label)!
}

async function mountPage(items: Record<string, unknown>[] = []) {
  api.getMaintenanceSchedules.mockResolvedValue({ data: items })
  const wrapper = await mountSuspended(MaintenancePage, { attachTo: document.body })
  await flushPromises()
  return wrapper
}

async function openCreate(items: Record<string, unknown>[] = []) {
  const wrapper = await mountPage(items)
  await wrapper.findAll('button').find((b) => b.text() === '新規作成')!.trigger('click')
  await flushPromises()
  return wrapper
}

async function openEdit(item: Record<string, unknown>) {
  const wrapper = await mountPage([item])
  await wrapper.find('button[aria-label="編集"]').trigger('click')
  await flushPromises()
  return wrapper
}

const EMPTY = 'メンテナンス予定がありません'
const LOAD_ERROR = '[data-testid="maintenance-load-error"]'
const rejection = () => ({ statusCode: 409, data: { error: { code: 'ADMIN_004', message: 'BE の理由' } } })

const setTimezone = (timezone: string) => {
  useAuthStore().user = { timezone } as ReturnType<typeof useAuthStore>['user']
}

describe('運営のメンテナンス予定', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴うため、先に済ませる（platform-i18n.spec.ts と同じ）
  beforeAll(async () => {
    await useNuxtApp().$i18n.setLocale('en')
    await useNuxtApp().$i18n.setLocale('ja')
  }, 60_000)

  beforeEach(async () => {
    vi.resetAllMocks()
    confirmation.current = null
    setTimezone('Asia/Tokyo')
    api.getMaintenanceMode.mockResolvedValue({ data: { mode: 'NORMAL' } })
    await useNuxtApp().$i18n.setLocale('ja')
  })
  afterEach(() => { useAuthStore().user = null })

  describe('BE の列挙と一致する', () => {
    const readEnum = (name: string) => {
      const path = resolve(__dirname, `../../../../../backend/src/main/java/com/mannschaft/app/admin/${name}.java`)
      const body = readFileSync(path, 'utf-8').replace(/\/\*[\s\S]*?\*\/|\/\/.*/g, '')
      return /enum \w+ \{([^};]*)/.exec(body)![1]!.split(',').map((v) => v.trim()).filter(Boolean)
    }
    it('モード', () => expect([...MAINTENANCE_MODES].sort()).toEqual(readEnum('MaintenanceMode').sort()))
    it('状態', () => expect([...MAINTENANCE_STATUSES].sort()).toEqual(readEnum('MaintenanceStatus').sort()))
  })

  it('選択肢は読み取り専用と完全メンテナンスで、初期値の完全メンテナンスがオフセット付きの日時とともに送られる', async () => {
    const wrapper = await openCreate()
    expect(wrapper.findComponent(Select).props('options')).toEqual([
      { label: '読み取り専用', value: 'READ_ONLY', description: DESCRIPTIONS.ja[0] },
      { label: '完全メンテナンス', value: 'MAINTENANCE', description: DESCRIPTIONS.ja[1] },
    ])
    await fill({
      'maintenance-title': 'T', 'maintenance-starts-at': '2099-01-01T10:00', 'maintenance-ends-at': '2099-01-01T12:00',
    })
    dialogButton('作成').click()
    await flushPromises()
    expect(api.createMaintenanceSchedule).toHaveBeenCalledExactlyOnceWith({
      title: 'T', message: '', mode: 'MAINTENANCE',
      startsAt: '2099-01-01T10:00:00+09:00', endsAt: '2099-01-01T12:00:00+09:00',
    })
    expect(success).toHaveBeenCalledWith('メンテナンス予定を作成しました')
  })

  it('選んだ読み取り専用が送られる', async () => {
    const wrapper = await openCreate()
    wrapper.findComponent(Select).vm.$emit('update:modelValue', 'READ_ONLY')
    await fill({
      'maintenance-title': 'T', 'maintenance-starts-at': '2099-01-01T10:00', 'maintenance-ends-at': '2099-01-01T12:00',
    })
    dialogButton('作成').click()
    await flushPromises()
    expect(api.createMaintenanceSchedule.mock.calls[0]![0].mode).toBe('READ_ONLY')
  })

  it('選択肢ごとに説明が出て、選んでいるモードの説明が欄の下に出る', async () => {
    const wrapper = await openCreate()
    const combobox = document.querySelector<HTMLElement>('[role="dialog"] [role="combobox"]')!
    const hint = () => document.querySelector('#maintenance-mode-description')?.textContent?.trim()
    expect(hint()).toBe(DESCRIPTIONS.ja[1])
    expect(combobox.getAttribute('aria-describedby')).toBe('maintenance-mode-description')

    combobox.click()
    await flushPromises()
    const options = [...document.querySelectorAll('[role="option"]')]
    expect(options.map((o) => [...o.querySelectorAll('span')].map((e) => e.textContent?.trim()).filter(Boolean))).toEqual([
      ['読み取り専用', DESCRIPTIONS.ja[0]],
      ['完全メンテナンス', DESCRIPTIONS.ja[1]],
    ])

    // 名前は短いまま、説明は補足として読み上げられる
    expect(options.map((o) => o.getAttribute('aria-label'))).toEqual(['読み取り専用', '完全メンテナンス'])
    expect(options.map((o) => document.getElementById(o.getAttribute('aria-describedby') ?? '')?.textContent?.trim()))
      .toEqual(DESCRIPTIONS.ja)

    wrapper.findComponent(Select).vm.$emit('update:modelValue', 'READ_ONLY')
    await flushPromises()
    expect(hint()).toBe(DESCRIPTIONS.ja[0])
  })

  it.each(MAINTENANCE_MODES.map((mode, i) => [mode, DESCRIPTIONS.ja[i]!] as const))('編集画面でも、%s の予定のモードの説明が欄の下に出る', async (mode, description) => {
    await openEdit({ ...BASE, mode })
    expect(document.querySelector('#maintenance-mode-description')?.textContent?.trim()).toBe(description)
  })

  it('画面が知らないモードの予定を編集しても、訳のキーを説明として出さない', async () => {
    await openEdit({ ...BASE, mode: 'PARTIAL' })
    expect(document.querySelector('#maintenance-mode-description')).toBeNull()
    expect(document.querySelector('[role="dialog"] [role="combobox"]')!.hasAttribute('aria-describedby')).toBe(false)
  })

  // 全言語を画面で切り替えると読み込みが重く、並走する他のテストを時間切れにするため、画面は ja / en で見て残りは訳の表で見る
  it.each(Object.entries(LABELS))('%s: モードと状態の訳と、モードの説明がすべてある', (lang, labels) => {
    const path = resolve(__dirname, `../../../../app/locales/${lang}/admin_platform.json`)
    const m = JSON.parse(readFileSync(path, 'utf-8')).admin_platform.maintenance as Record<string, string>
    expect([
      ...MAINTENANCE_MODES.map((v) => m[`mode_${v.toLowerCase()}`]),
      ...MAINTENANCE_STATUSES.map((v) => m[`status_${v.toLowerCase()}`]),
    ].join('|')).toBe(labels)
    expect(MAINTENANCE_MODES.map((v) => m[`mode_${v.toLowerCase()}_description`])).toEqual(DESCRIPTIONS[lang as keyof typeof DESCRIPTIONS])
  })

  it.each(['ja', 'en'] as const)('%s: 一覧のモードと状態が訳で出て、未知の値は生の値で出る', async (lang) => {
    await useNuxtApp().$i18n.setLocale(lang)
    const wrapper = await mountPage([
      ...MAINTENANCE_STATUSES.map((status, i) => ({ ...BASE, id: i + 1, status, mode: MAINTENANCE_MODES[i % 2] })),
      { ...BASE, id: 9, status: 'PAUSED', mode: 'PARTIAL' },
    ])
    const cells = wrapper.findAll('tbody tr').map((tr) => [1, 2].map((i) => tr.findAll('td')[i]!.text()))
    expect([cells[0]![0], cells[1]![0], ...cells.slice(0, 4).map((c) => c[1])].join('|')).toBe(LABELS[lang])
    expect(cells[4]).toEqual(['PARTIAL', 'PAUSED'])
  })

  describe('編集', () => {
    it('日時が利用者のタイムゾーンの壁時計で埋まり、直した日時だけがそのオフセットで送られる', async () => {
      setTimezone('America/New_York')
      await openEdit(BASE)
      expect(input('maintenance-starts-at').value).toBe('2026-12-23T20:00')
      expect(input('maintenance-ends-at').value).toBe('2026-12-23T22:00')
      await fill({ 'maintenance-ends-at': '2026-12-23T23:30' })
      dialogButton('更新').click()
      await flushPromises()
      expect(api.updateMaintenanceSchedule).toHaveBeenCalledExactlyOnceWith(1, {
        title: BASE.title, message: '本文', mode: 'READ_ONLY',
        startsAt: BASE.startsAt, endsAt: '2026-12-23T23:30:00-05:00',
      })
    })

    it('タイトルだけ直したとき、秒や夏時間終了の重複時刻でも日時が変わらない', async () => {
      setTimezone('America/New_York')
      // 01:30 は2回来る。後の方（-05:00）は壁時計だけからは復元できない
      const item = { ...BASE, startsAt: '2026-11-01T01:30:15-05:00', endsAt: '2026-11-01T03:00:30-05:00' }
      await openEdit(item)
      await fill({ 'maintenance-title': '改題' })
      dialogButton('更新').click()
      await flushPromises()
      expect(api.updateMaintenanceSchedule.mock.calls[0]![1]).toMatchObject({
        title: '改題', startsAt: item.startsAt, endsAt: item.endsAt,
      })
    })

    it('夏時間の開始で存在しない時刻は送らず、欄のそばに案内を出す', async () => {
      setTimezone('America/New_York')
      await openEdit(BASE)
      await fill({ 'maintenance-starts-at': '2027-03-14T02:30', 'maintenance-ends-at': '2027-03-14T05:00' })
      dialogButton('更新').click()
      await flushPromises()
      expect(api.updateMaintenanceSchedule).not.toHaveBeenCalled()
      expect(errorText('maintenance-starts-at')).toContain('夏時間')
      expect(errorText('maintenance-ends-at')).toBeUndefined()
    })
  })

  describe('入力不足と BE の拒否', () => {
    it('空のまま作成すると送らず、欄ごとに理由を出し、埋めると消える', async () => {
      await openCreate()
      expect(errorText('maintenance-title')).toBeUndefined()
      await fill({ 'maintenance-title': '  ' })
      dialogButton('作成').click()
      await flushPromises()
      expect(errorText('maintenance-title')).toBe('タイトルを入力してください')
      expect(errorText('maintenance-starts-at')).toBe('開始日時を入力してください')
      expect(errorText('maintenance-ends-at')).toBe('終了日時を入力してください')
      expect(input('maintenance-title').getAttribute('aria-describedby')).toBe('maintenance-title-error')
      await fill({ 'maintenance-title': 'T' })
      expect(errorText('maintenance-title')).toBeUndefined()
      expect(api.createMaintenanceSchedule).not.toHaveBeenCalled()
    })

    it.each(['2099-01-01T10:00', '2099-01-01T09:00'])('終了 %s が開始以前なら送らない', async (endsAt) => {
      await openCreate()
      await fill({
        'maintenance-title': 'T', 'maintenance-starts-at': '2099-01-01T10:00', 'maintenance-ends-at': endsAt,
      })
      dialogButton('作成').click()
      await flushPromises()
      expect(errorText('maintenance-ends-at')).toBe('終了日時は開始日時より後にしてください')
      expect(api.createMaintenanceSchedule).not.toHaveBeenCalled()
    })

    it('作成を二度押ししても1件しか送らない', async () => {
      let finish!: () => void
      api.createMaintenanceSchedule.mockReturnValue(new Promise<void>((r) => { finish = r }))
      await openCreate()
      await fill({
        'maintenance-title': 'T', 'maintenance-starts-at': '2099-01-01T10:00', 'maintenance-ends-at': '2099-01-01T12:00',
      })
      const button = dialogButton('作成')
      button.click()
      button.click()
      await flushPromises()
      button.click()
      expect(api.createMaintenanceSchedule).toHaveBeenCalledTimes(1)
      finish()
      await flushPromises()
      expect(api.createMaintenanceSchedule).toHaveBeenCalledTimes(1)
    })

    it('BE が断ったら理由を出し、入力を残したまま送り直せる', async () => {
      api.createMaintenanceSchedule.mockRejectedValueOnce({
        statusCode: 409, data: { error: { code: 'ADMIN_005', message: 'BE が返した理由' } },
      })
      await openCreate()
      await fill({
        'maintenance-title': 'T', 'maintenance-starts-at': '2099-01-01T10:00', 'maintenance-ends-at': '2099-01-01T12:00',
      })
      dialogButton('作成').click()
      await flushPromises()
      expect(showError).toHaveBeenCalledExactlyOnceWith('エラーが発生しました', 'BE が返した理由')
      expect(input('maintenance-title').value).toBe('T')
      dialogButton('作成').click()
      await flushPromises()
      expect(api.createMaintenanceSchedule).toHaveBeenCalledTimes(2)
    })

    it.each([
      ['開始', 'SCHEDULED', 'activateMaintenanceSchedule', '開始に失敗しました'],
      ['完了', 'ACTIVE', 'completeMaintenanceSchedule', '完了に失敗しました'],
    ] as const)('%sを断られたら理由を出し、通信断なら操作名を出す', async (label, status, method, fallback) => {
      const wrapper = await mountPage([{ ...BASE, status }])
      const button = wrapper.findAll('button').find((b) => b.text() === label)!
      api[method].mockRejectedValueOnce({ statusCode: 409, data: { error: { code: 'ADMIN_004', message: 'BE の理由' } } })
      await button.trigger('click')
      await flushPromises()
      expect(showError).toHaveBeenLastCalledWith('エラーが発生しました', 'BE の理由')
      api[method].mockRejectedValueOnce(new Error('network'))
      await vi.waitFor(() => expect(button.attributes('disabled')).toBeUndefined(), 3000)
      await button.trigger('click')
      await flushPromises()
      expect(showError).toHaveBeenLastCalledWith('エラーが発生しました', fallback)
    })
  })

  describe('編集・削除のボタン', () => {
    it('予定の行にだけ、読み上げ名の付いた編集と削除が出る', async () => {
      const wrapper = await mountPage(MAINTENANCE_STATUSES.map((status, i) => ({ ...BASE, id: i + 1, status })))
      const rows = wrapper.findAll('tbody tr')
      const names = rows.map((tr) => tr.findAll('button').map((b) => b.attributes('aria-label')))
      expect(names).toEqual([['開始', '編集', '削除'], ['完了'], [], []])
    })

    it('削除は確認で承諾したときだけ行う', async () => {
      const wrapper = await mountPage([BASE])
      await wrapper.find('button[aria-label="削除"]').trigger('click')
      const { message, accept } = confirmation.current as Confirmation
      expect(message).toContain('定期メンテナンス')
      expect(message).toContain('取り消せません')
      expect(api.deleteMaintenanceSchedule).not.toHaveBeenCalled()
      accept()
      await flushPromises()
      expect(api.deleteMaintenanceSchedule).toHaveBeenCalledExactlyOnceWith(1)
      expect(success).toHaveBeenCalledWith('メンテナンス予定を削除しました')
    })
  })

  describe('二度押し', () => {
    it.each([
      ['開始', 'SCHEDULED', 'ACTIVE', 'activateMaintenanceSchedule'],
      ['完了', 'ACTIVE', 'COMPLETED', 'completeMaintenanceSchedule'],
    ] as const)('%sは送信中に同じ予定へ重ねて送らず、送信中と分かる', async (label, status, next, method) => {
      let finish!: () => void
      api[method].mockReturnValue(new Promise<void>((r) => { finish = r }))
      const wrapper = await mountPage([{ ...BASE, status }, { ...BASE, id: 2, status }])
      const [first, other] = wrapper.findAll('button').filter((b) => b.text() === label)
      const element = first!.element as HTMLButtonElement
      element.click()
      element.click()
      await flushPromises()
      element.click()
      expect(api[method]).toHaveBeenCalledExactlyOnceWith(1)
      expect(element.disabled).toBe(true)
      expect(first!.find('.p-button-loading-icon').exists()).toBe(true)
      expect(wrapper.findAll('tbody tr')[0]!.findAll('button').every((b) => (b.element as HTMLButtonElement).disabled)).toBe(true)
      expect((other!.element as HTMLButtonElement).disabled).toBe(false)
      api.getMaintenanceSchedules.mockResolvedValue({ data: [{ ...BASE, status: next }] })
      finish()
      await flushPromises()
      expect(api[method]).toHaveBeenCalledTimes(1)
    })

    it('開始の直後に同じ位置へ出る完了を、続けて押しても送らない', async () => {
      const wrapper = await mountPage([BASE])
      api.getMaintenanceSchedules.mockResolvedValue({ data: [{ ...BASE, status: 'ACTIVE' }] })
      await wrapper.findAll('button').find((b) => b.text() === '開始')!.trigger('click')
      await flushPromises()
      const complete = wrapper.findAll('button').find((b) => b.text() === '完了')!
      const element = complete.element as HTMLButtonElement
      element.click()
      await flushPromises()
      expect(api.completeMaintenanceSchedule).not.toHaveBeenCalled()
      await vi.waitFor(() => expect(element.disabled).toBe(false), 3000)
      element.click()
      await flushPromises()
      expect(api.completeMaintenanceSchedule).toHaveBeenCalledExactlyOnceWith(1)
    })

    it('削除の確認を二度承諾しても1回しか送らない', async () => {
      const wrapper = await mountPage([BASE])
      await wrapper.find('button[aria-label="削除"]').trigger('click')
      const { accept } = confirmation.current as Confirmation
      accept()
      accept()
      await flushPromises()
      expect(api.deleteMaintenanceSchedule).toHaveBeenCalledTimes(1)
    })
  })

  describe('古い画面と取得失敗', () => {
    it.each([
      ['開始', 'SCHEDULED', 'activateMaintenanceSchedule'],
      ['完了', 'ACTIVE', 'completeMaintenanceSchedule'],
      ['削除', 'SCHEDULED', 'deleteMaintenanceSchedule'],
    ] as const)('%sを断られたら一覧を取り直し、古いボタンを残さない', async (label, status, method) => {
      const wrapper = await mountPage([{ ...BASE, status }])
      api.getMaintenanceSchedules.mockResolvedValue({ data: [{ ...BASE, status: 'COMPLETED' }] })
      api[method].mockRejectedValueOnce(rejection())
      await wrapper.find(`tbody button[aria-label="${label}"]`).trigger('click')
      if (label === '削除') (confirmation.current as Confirmation).accept()
      await flushPromises()
      expect(showError).toHaveBeenCalledExactlyOnceWith('エラーが発生しました', 'BE の理由')
      expect(wrapper.find('tbody').text()).toContain('完了')
      expect(wrapper.findAll('tbody button')).toHaveLength(0)
    })

    it('更新を断られたら一覧を取り直し、ダイアログと入力は残す', async () => {
      const wrapper = await openEdit(BASE)
      await fill({ 'maintenance-title': '改題' })
      api.getMaintenanceSchedules.mockResolvedValue({ data: [{ ...BASE, status: 'ACTIVE' }] })
      api.updateMaintenanceSchedule.mockRejectedValueOnce(rejection())
      dialogButton('更新').click()
      await flushPromises()
      expect(showError).toHaveBeenCalledExactlyOnceWith('エラーが発生しました', 'BE の理由')
      expect(input('maintenance-title').value).toBe('改題')
      expect(wrapper.find('tbody').text()).toContain('実施中')
    })

    it('通信断なら一覧を残して取得失敗を示し、再試行するまで古い一覧から操作させない', async () => {
      const wrapper = await mountPage([BASE])
      api.activateMaintenanceSchedule.mockRejectedValueOnce(new Error('network'))
      api.getMaintenanceSchedules.mockRejectedValueOnce(new Error('network'))
      const start = wrapper.findAll('button').find((b) => b.text() === '開始')!
      await start.trigger('click')
      await flushPromises()
      expect(showError).toHaveBeenCalledExactlyOnceWith('エラーが発生しました', '開始に失敗しました')
      expect(wrapper.find('tbody').text()).toContain(BASE.title)
      expect(wrapper.text()).not.toContain(EMPTY)
      expect(wrapper.find(LOAD_ERROR).exists()).toBe(true)
      expect((start.element as HTMLButtonElement).disabled).toBe(true)
      await wrapper.find(`${LOAD_ERROR} button`).trigger('click')
      await flushPromises()
      expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
      await vi.waitFor(() => expect((start.element as HTMLButtonElement).disabled).toBe(false), 3000)
    })

    it('初回の取得に失敗したら「予定がありません」とせず、再試行で一覧が出る', async () => {
      api.getMaintenanceSchedules.mockRejectedValueOnce({ statusCode: 403 })
      const wrapper = await mountPage([BASE])
      expect(wrapper.find(LOAD_ERROR).exists()).toBe(true)
      expect(wrapper.text()).not.toContain(EMPTY)
      await wrapper.find(`${LOAD_ERROR} button`).trigger('click')
      await flushPromises()
      expect(wrapper.find(LOAD_ERROR).exists()).toBe(false)
      expect(wrapper.find('tbody').text()).toContain(BASE.title)
    })
  })

  it('タイトルは BE の上限の200文字までしか入力できない', async () => {
    await openCreate()
    expect(input('maintenance-title').maxLength).toBe(200)
  })
})
