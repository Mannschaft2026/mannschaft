// @vitest-environment happy-dom
/**
 * CMP-261230-2247 ダイジェスト自動生成設定の保存（受け入れ条件 AC-8〜18）。
 *
 * API composable だけを差し替え、updateConfig に実際に渡した本文を検査する。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import PrimeVue from 'primevue/config'
import DigestConfigForm from '~/components/timeline-digest/DigestConfigForm.vue'

const { getConfig, updateConfig, notifyError, notifySuccess } = vi.hoisted(() => ({
  getConfig: vi.fn(),
  updateConfig: vi.fn(),
  notifyError: vi.fn(),
  notifySuccess: vi.fn(),
}))
mockNuxtImport('useTimelineDigestApi', () => () => ({ getConfig, updateConfig }))
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: notifySuccess }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

/** 値と操作不可状態を観測でき、利用者の入力を update:modelValue で再現できる入力部品の代役。 */
function inputStub(name: string) {
  return defineComponent({
    name,
    props: {
      modelValue: { type: null, default: undefined },
      options: { type: Array, default: undefined },
      disabled: { type: Boolean, default: false },
    },
    emits: ['update:modelValue'],
    setup: (props) => () =>
      h('div', {
        'data-value': JSON.stringify(props.modelValue ?? null),
        'data-disabled': String(props.disabled),
      }),
  })
}

const ButtonStub = defineComponent({
  name: 'Button',
  props: {
    label: { type: String, default: '' },
    disabled: { type: Boolean, default: false },
    loading: { type: Boolean, default: false },
  },
  emits: ['click'],
  setup:
    (props, { emit }) =>
    () =>
      h(
        'button',
        {
          disabled: props.disabled,
          'data-loading': String(props.loading),
          onClick: () => emit('click'),
        },
        props.label,
      ),
})

const stubs = {
  Button: ButtonStub,
  PageLoading: true,
  ToggleSwitch: inputStub('ToggleSwitch'),
  Select: inputStub('Select'),
  InputText: inputStub('InputText'),
  Checkbox: inputStub('Checkbox'),
}

async function render() {
  const wrapper = mount(DigestConfigForm, {
    props: { scopeType: 'TEAM', scopeId: 101 } as unknown as InstanceType<
      typeof DigestConfigForm
    >['$props'],
    global: { mocks: { $t: (key: string) => key }, stubs },
  })
  await flushPromises()
  return wrapper
}

const id = (name: string) => `[data-testid="digest-config-${name}"]`
const has = (w: VueWrapper, name: string) => w.find(id(name)).exists()
const value = (w: VueWrapper, name: string) =>
  JSON.parse(w.get(id(name)).attributes('data-value')!) as unknown
const options = (w: VueWrapper, name: string) =>
  (w.getComponent(id(name)) as VueWrapper).props('options' as never) as unknown[]

async function input(w: VueWrapper, name: string, next: unknown) {
  ;(w.getComponent(id(name)) as VueWrapper).vm.$emit('update:modelValue', next)
  await flushPromises()
}

async function save(w: VueWrapper) {
  await w.get(id('save')).trigger('click')
  await flushPromises()
}

const sent = (call = 0) => updateConfig.mock.calls[call]![0] as Record<string, unknown>

/** 全項目が非既定値の保存済み設定。 */
function stored(overrides: Record<string, unknown> = {}) {
  return {
    id: 1,
    scheduleType: 'WEEKLY',
    scheduleTime: '21:15:00',
    scheduleDayOfWeek: 3,
    lastExecutedAt: null,
    timezone: 'America/New_York',
    digestStyle: 'NARRATIVE',
    includeReactions: false,
    includePolls: false,
    includeDiffFromPrevious: true,
    autoPublish: true,
    stylePresets: '{"tone":"casual"}',
    minPostsThreshold: 7,
    maxPostsPerDigest: 42,
    contentMaxChars: 1234,
    language: 'en',
    customPromptSuffix: '追記',
    autoTagIds: '[1, 2]',
    isEnabled: true,
    ...overrides,
  }
}

const load = (overrides: Record<string, unknown> = {}) =>
  getConfig.mockResolvedValue({ data: stored(overrides) })

function apiError(statusCode: number, code?: string) {
  return Object.assign(new Error(`HTTP ${statusCode}`), {
    statusCode,
    data: code ? { error: { code } } : undefined,
  })
}

describe('CMP-261230-2247 自動生成設定の保存', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    load()
    updateConfig.mockResolvedValue({ data: {} })
  })

  it('AC-8 未設定(404 DIGEST_014)は通知せず既定値を表示し、そのまま isEnabled=false で保存できる', async () => {
    getConfig.mockRejectedValue(apiError(404, 'DIGEST_014'))
    const w = await render()

    expect(notifyError).not.toHaveBeenCalled()
    expect(has(w, 'load-error')).toBe(false)
    expect(value(w, 'enabled')).toBe(false)
    expect(value(w, 'schedule-type')).toBe('WEEKLY')
    expect(value(w, 'day-of-week')).toBe(1)
    expect(value(w, 'time')).toBe('09:00')
    expect(value(w, 'timezone')).toBe('Asia/Tokyo')
    expect(value(w, 'style')).toBe('SUMMARY')

    await save(w)
    expect(sent()).toEqual({
      scopeType: 'TEAM',
      scopeId: 101,
      scheduleType: 'WEEKLY',
      scheduleDayOfWeek: 1,
      scheduleTime: '09:00',
      timezone: 'Asia/Tokyo',
      digestStyle: 'SUMMARY',
      isEnabled: false,
    })
  })

  it.each([
    ['別の404', apiError(404, 'TEAM_001')],
    ['コード無し404', apiError(404)],
    ['403', apiError(403, 'COMMON_002')],
    ['500', apiError(500)],
    ['通信失敗', new TypeError('Failed to fetch')],
  ])('AC-9 取得失敗(%s)は保存させず、再読み込みで復帰する', async (_, error) => {
    getConfig.mockRejectedValue(error)
    const w = await render()

    expect(has(w, 'load-error')).toBe(true)
    expect(w.get(id('save')).attributes('disabled')).toBeDefined()
    await save(w)
    expect(updateConfig).not.toHaveBeenCalled()

    load()
    await w.get(id('reload')).trigger('click')
    await flushPromises()

    expect(has(w, 'load-error')).toBe(false)
    expect(value(w, 'time')).toBe('21:15')
    expect(w.get(id('save')).attributes('disabled')).toBeUndefined()
    await save(w)
    expect(updateConfig).toHaveBeenCalledOnce()
  })

  it('AC-10a 契約どおりの本文を送り、cron 文字列を含まない', async () => {
    const w = await render()
    await save(w)

    for (const key of [
      'scopeType',
      'scopeId',
      'scheduleType',
      'timezone',
      'digestStyle',
      'isEnabled',
    ]) {
      expect(sent()[key], key).toBeDefined()
    }
    expect(sent().scheduleTime).toMatch(/^\d{2}:\d{2}(:\d{2})?$/)
    expect(sent().scheduleDayOfWeek).toBe(3)
    expect(JSON.stringify(sent())).not.toContain('* *')
  })

  it.each(['DAILY', 'MONTHLY'])('AC-10a %s へ切り替えたら曜日を送らない', async (type) => {
    const w = await render()
    await input(w, 'schedule-type', type)
    expect(has(w, 'day-of-week')).toBe(false)
    expect(has(w, 'monthly-hint')).toBe(type === 'MONTHLY')
    await save(w)
    expect(sent().scheduleType).toBe(type)
    expect(sent()).not.toHaveProperty('scheduleDayOfWeek')
  })

  it('AC-10a 曜日0(日曜)を未選択扱いせず送る', async () => {
    const w = await render()
    await input(w, 'day-of-week', 0)
    await save(w)
    expect(sent().scheduleDayOfWeek).toBe(0)
  })

  it('AC-11 トグルだけ変えると他の全項目は読み込んだ値のまま送る', async () => {
    const w = await render()
    await input(w, 'enabled', false)
    await save(w)

    expect(sent()).toEqual({
      scopeType: 'TEAM',
      scopeId: 101,
      scheduleType: 'WEEKLY',
      scheduleDayOfWeek: 3,
      scheduleTime: '21:15:00',
      timezone: 'America/New_York',
      digestStyle: 'NARRATIVE',
      isEnabled: false,
      autoPublish: true,
      includeReactions: false,
      includePolls: false,
      includeDiffFromPrevious: true,
      stylePresets: '{"tone":"casual"}',
      minPostsThreshold: 7,
      maxPostsPerDigest: 42,
      contentMaxChars: 1234,
      language: 'en',
      customPromptSuffix: '追記',
      autoTagIds: [1, 2],
    })
  })

  it.each([
    [null, null],
    ['[]', []],
    ['[1, 2]', [1, 2]],
  ])('AC-12 autoTagIds %s を配列へ戻して送る', async (raw, expected) => {
    load({ autoTagIds: raw })
    const w = await render()
    await save(w)
    expect(sent().autoTagIds).toEqual(expected)
  })

  it.each(['[1,', '{"a":1}', '3', '["1"]', '[1.5]', '[9007199254740993]'])(
    'AC-12 不正な autoTagIds %s はエラーを表示し PUT を出さない',
    async (raw) => {
      load({ autoTagIds: raw })
      const w = await render()
      expect(has(w, 'auto-tag-error')).toBe(true)
      await save(w)
      expect(updateConfig).not.toHaveBeenCalled()
    },
  )

  it('AC-13a MANUAL・時刻nullはスタイルだけ変えてもそのまま送る', async () => {
    load({ scheduleType: 'MANUAL', scheduleTime: null, scheduleDayOfWeek: null, isEnabled: true })
    const w = await render()
    await input(w, 'style', 'TEMPLATE')
    await save(w)

    expect(sent()).toMatchObject({
      scheduleType: 'MANUAL',
      scheduleTime: null,
      isEnabled: true,
      digestStyle: 'TEMPLATE',
    })
    expect(sent()).not.toHaveProperty('scheduleDayOfWeek')
  })

  it('AC-13b MANUAL ではトグルが操作不可で「手動のみ」を表示し、時刻欄を出さない', async () => {
    load({ scheduleType: 'MANUAL', scheduleTime: null, scheduleDayOfWeek: null })
    const w = await render()
    expect(w.get(id('enabled')).attributes('data-disabled')).toBe('true')
    expect(has(w, 'manual-hint')).toBe(true)
    expect(has(w, 'time')).toBe(false)
  })

  it('AC-13b 自動生成から MANUAL へ切り替えても isEnabled・時刻は読み込み値を送る', async () => {
    const w = await render()
    await input(w, 'enabled', false)
    await input(w, 'time', '22:10')
    await input(w, 'schedule-type', 'MANUAL')
    await save(w)
    expect(sent()).toMatchObject({ isEnabled: true, scheduleTime: '21:15:00' })
  })

  it('AC-13c MANUAL から WEEKLY へは曜日・時刻を満たすまで PUT を出さない', async () => {
    load({ scheduleType: 'MANUAL', scheduleTime: null, scheduleDayOfWeek: null })
    const w = await render()
    await input(w, 'schedule-type', 'WEEKLY')
    await save(w)
    expect(updateConfig).not.toHaveBeenCalled()
    expect(has(w, 'time-error')).toBe(true)
    expect(has(w, 'day-error')).toBe(true)

    await input(w, 'day-of-week', 0)
    await save(w)
    expect(updateConfig).not.toHaveBeenCalled()
    expect(has(w, 'day-error')).toBe(false)
    expect(has(w, 'time-error')).toBe(true)

    await input(w, 'time', '08:30')
    await save(w)
    expect(sent()).toMatchObject({
      scheduleType: 'WEEKLY',
      scheduleDayOfWeek: 0,
      scheduleTime: '08:30',
    })
  })

  it('AC-14 時刻欄を触らなければ秒を保持し、編集したら HH:mm で送る', async () => {
    load({ scheduleTime: '21:15:30' })
    const w = await render()
    expect(value(w, 'time')).toBe('21:15')
    await input(w, 'enabled', false)
    await save(w)
    expect(sent().scheduleTime).toBe('21:15:30')

    await input(w, 'time', '22:10')
    await save(w)
    expect(sent(1).scheduleTime).toBe('22:10')
  })

  it('AC-15 OFF でもスケジュール入力を表示し、選択中の値を送る', async () => {
    load({ isEnabled: false })
    const w = await render()
    for (const name of ['schedule-type', 'day-of-week', 'time', 'timezone']) {
      expect(has(w, name), name).toBe(true)
    }
    await save(w)
    expect(sent()).toMatchObject({
      isEnabled: false,
      scheduleType: 'WEEKLY',
      scheduleDayOfWeek: 3,
      scheduleTime: '21:15:00',
      timezone: 'America/New_York',
    })
  })

  it('AC-16 一覧に無い保存済みタイムゾーンも選択肢の先頭に出し、そのまま再送する', async () => {
    load({ timezone: 'Etc/GMT-9' })
    const w = await render()
    expect(value(w, 'timezone')).toBe('Etc/GMT-9')
    expect(options(w, 'timezone')[0]).toBe('Etc/GMT-9')
    expect(options(w, 'timezone')).toContain('Asia/Tokyo')
    await save(w)
    expect(sent().timezone).toBe('Etc/GMT-9')
  })

  it.each([
    ['400', apiError(400, 'DIGEST_022')],
    ['403', apiError(403, 'COMMON_002')],
    ['通信失敗', new TypeError('Failed to fetch')],
  ])('AC-17 保存失敗(%s)は成功通知せず、編集内容を保って再試行できる', async (_, error) => {
    updateConfig.mockRejectedValueOnce(error)
    const w = await render()
    await input(w, 'time', '22:10')
    await save(w)

    expect(notifySuccess).not.toHaveBeenCalled()
    expect(notifyError).toHaveBeenCalledWith('timeline_digest.error_save_config')
    expect(value(w, 'time')).toBe('22:10')
    expect(w.get(id('save')).attributes('data-loading')).toBe('false')

    await save(w)
    expect(updateConfig).toHaveBeenCalledTimes(2)
    expect(sent(1).scheduleTime).toBe('22:10')
    expect(notifySuccess).toHaveBeenCalledOnce()
  })

  it.each([
    ['成功', () => Promise.resolve({ data: {} })],
    ['失敗', () => Promise.reject(new TypeError('Failed to fetch'))],
  ])('保存中は全入力欄を操作不可にし、保存が%sで終わると戻す', async (_, finish) => {
    let release!: () => void
    updateConfig.mockReturnValue(
      new Promise<void>((done) => {
        release = done
      }).then(finish),
    )
    const names = ['enabled', 'schedule-type', 'day-of-week', 'time', 'timezone', 'style']
    const w = await render()
    const disabled = () => names.map((name) => [name, w.get(id(name)).attributes('data-disabled')])

    expect(disabled()).toEqual(names.map((name) => [name, 'false']))
    await save(w)
    expect(disabled()).toEqual(names.map((name) => [name, 'true']))
    release()
    await flushPromises()
    expect(disabled()).toEqual(names.map((name) => [name, 'false']))
  })

  it('タイムゾーンは該当なしの検索をして閉じても、選択中の値を表示し検索語を残さない', async () => {
    const others = Object.fromEntries(Object.entries(stubs).filter(([name]) => name !== 'Select'))
    const w = mount(DigestConfigForm, {
      props: { scopeType: 'TEAM', scopeId: 101 } as unknown as InstanceType<
        typeof DigestConfigForm
      >['$props'],
      global: { mocks: { $t: (key: string) => key }, plugins: [PrimeVue], stubs: others },
      attachTo: document.body,
    })
    await flushPromises()
    const select = w
      .findAllComponents({ name: 'Select' })
      .find((c) => c.attributes('data-testid') === 'digest-config-timezone')!
    const vm = select.vm as unknown as {
      show: () => void
      hide: () => void
      onFilterChange: (event: unknown) => void
      filterValue: string | null
    }
    const label = () => select.get('[role="combobox"]').text()
    expect(label()).toBe('America/New_York')

    vm.show()
    await flushPromises()
    vm.onFilterChange({ value: 'zzzz', target: { value: 'zzzz' } })
    await flushPromises()
    vm.hide()
    // PrimeVue の hide は setTimeout で遅れて閉じる
    await new Promise((done) => setTimeout(done, 10))
    await flushPromises()

    expect(vm.filterValue).toBeNull()
    expect(label()).toBe('America/New_York')
    w.unmount()
  })

  it('AC-18 匿名メンバーチェックと cron 欄を表示しない', async () => {
    const w = await render()
    expect(w.findAllComponents({ name: 'Checkbox' })).toHaveLength(0)
    expect(w.text()).not.toMatch(/include_anonymous|cron/)
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('AC-18 %s に画面の全キーが揃う', (locale) => {
    const keys = Object.keys(
      (
        JSON.parse(
          readFileSync(
            resolve(process.cwd(), 'app/locales', locale, 'timeline_digest.json'),
            'utf8',
          ),
        ) as { timeline_digest: Record<string, string> }
      ).timeline_digest,
    )
    const required = [
      'label_schedule_type',
      'schedule_manual',
      'schedule_daily',
      'schedule_weekly',
      'schedule_monthly',
      'label_day_of_week',
      ...[0, 1, 2, 3, 4, 5, 6].map((d) => `day_${d}`),
      'label_schedule_time',
      'label_timezone',
      'hint_manual_only',
      'hint_monthly',
      'error_time_required',
      'error_day_required',
      'error_invalid_auto_tags',
      'button_reload',
    ]
    expect(required.filter((k) => !keys.includes(k))).toEqual([])
    for (const removed of [
      'label_include_anonymous',
      'label_cron_expression',
      'placeholder_cron',
      'hint_cron',
    ]) {
      expect(keys).not.toContain(removed)
    }
  })
})
