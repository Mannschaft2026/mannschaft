// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref, type Ref } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import InviteTokenList from './InviteTokenList.vue'
import de from '~/locales/de/common.json'
import en from '~/locales/en/common.json'
import es from '~/locales/es/common.json'
import ja from '~/locales/ja/common.json'
import ko from '~/locales/ko/common.json'
import zh from '~/locales/zh/common.json'

/**
 * CMP-261010-1128 AC-1128-38（FE 試練）: 招待発行 UI の SUPPORTER の選択肢。
 * - 閉鎖中（useExtendedScopeOpen が偽。閉鎖・未取得・取得失敗）は SUPPORTER を出さない（BE は 403 FEATURE_GATE_001）。
 * - 開放中は、限定公開を含むメンバー限定以外で SUPPORTER を選べる。メンバー限定（membersOnly）は従来どおり出さない。
 * - 閉鎖中に SUPPORTER を選んだ状態の値（roleId 5）が残っていても、作成の要求に SUPPORTER を載せない（既定の MEMBER に戻す）。
 * マウント流儀は InviteTokenList.membersOnly.spec.ts に合わせる。
 */
const messages = { ja, en, zh, ko, es, de }
const t = createI18n({ legacy: false, locale: 'en', messages: structuredClone({ ja, en, zh, ko, es, de }) }).global.t
// gateOpen は ref にして、途中の閉鎖（開放→閉鎖）が useExtendedScopeOpen の computed を通って部品に伝わるようにする
const mocks = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn(), confirmRequire: vi.fn(), gateOpen: null as unknown as Ref<boolean> }))
mocks.gateOpen = ref(false)
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: mocks.confirmRequire }) }))
vi.stubGlobal('useConfirm', () => ({ require: mocks.confirmRequire }))
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => mocks }))
vi.mock('~/composables/useInviteTokenApi', () => ({ useInviteTokenApi: () => ({ downloadInviteTokenPdf: vi.fn() }) }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: (v: string) => v, formatDateTime: (v: string) => v, formatDateTimeSeconds: (v: string) => v }) }))
vi.mock('~/composables/useRouteAvailability', async (importOriginal) => {
  const { computed } = await import('vue')
  return { ...(await importOriginal<Record<string, unknown>>()), useExtendedScopeOpen: () => computed(() => mocks.gateOpen.value) }
})
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => mocks.gateOpen.value))
vi.stubGlobal('useApi', () => mocks.api)
vi.stubGlobal('useNotification', () => mocks)
vi.stubGlobal('useInviteTokenApi', () => ({ downloadInviteTokenPdf: vi.fn() }))
vi.stubGlobal('useDatetime', () => ({ formatDate: (v: string) => v, formatDateTime: (v: string) => v, formatDateTimeSeconds: (v: string) => v }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('onMounted', onMounted)

async function mountList(scopeType: 'team' | 'organization', membersOnly = false) {
  const wrapper = mount(InviteTokenList, {
    props: { scopeType, scopeId: 'scope-a', membersOnly },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'en', messages })],
      directives: { tooltip: () => {} },
      stubs: {
        DataTable: true,
        Column: true,
        Dialog: { props: ['visible', 'header'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
        Button: { props: ['label'], emits: ['click'], template: '<button @click="$emit(\'click\')">{{ label }}</button>' },
        Select: {
          props: ['options', 'modelValue'],
          emits: ['update:modelValue'],
          template: '<select :value="String(modelValue)" @change="$emit(\'update:modelValue\', Number($event.target.value))"><option v-for="o in options" :key="String(o.value)" :value="String(o.value)">{{ o.label }}</option></select>',
        },
        InputNumber: true,
      },
    },
  })
  await flushPromises()
  return wrapper
}
async function openForm(wrapper: Awaited<ReturnType<typeof mountList>>) {
  await wrapper.findAll('button').find(b => b.attributes('icon') === 'pi pi-plus')!.trigger('click')
}
const roleOptions = (wrapper: Awaited<ReturnType<typeof mountList>>) =>
  wrapper.findAll('select').find(s => s.text().includes(t('role.MEMBER')))!.findAll('option').map(o => o.text())

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = false
  mocks.api.mockReset().mockResolvedValue({ data: [] })
})

describe.each(['team', 'organization'] as const)('AC-1128-38 招待のロール選択と閉鎖（%s）', (scopeType) => {
  it('閉鎖中は SUPPORTER を出さず、開放中（メンバー限定でない＝公開・限定公開）は出す', async () => {
    const closed = await mountList(scopeType)
    await openForm(closed)
    expect(roleOptions(closed)).toEqual([t('role.MEMBER')])

    mocks.gateOpen.value = true
    const open = await mountList(scopeType)
    await openForm(open)
    expect(roleOptions(open)).toEqual([t('role.MEMBER'), t('role.SUPPORTER')])
  })

  it('開放中に SUPPORTER を選んだあと閉鎖になったら、作成の要求に SUPPORTER（roleId 5）を載せない', async () => {
    mocks.gateOpen.value = true
    const wrapper = await mountList(scopeType)
    await openForm(wrapper)
    const select = wrapper.findAll('select').find(s => s.text().includes(t('role.MEMBER')))!
    await select.setValue('5')
    mocks.gateOpen.value = false
    await flushPromises()
    expect(roleOptions(wrapper)).toEqual([t('role.MEMBER')])

    await wrapper.findAll('button').find(b => b.text() === t('button.create'))!.trigger('click')
    await flushPromises()
    const post = mocks.api.mock.calls.find(c => (c[1] as { method?: string } | undefined)?.method === 'POST')
    expect(post).toBeDefined()
    expect((post![1] as { body?: { roleId?: number } }).body?.roleId).not.toBe(5)
  })
})

describe('メンバー限定は開放中でも従来どおり出さない', () => {
  it('membersOnly では開放中も SUPPORTER を出さない（対照: 閉鎖中はメンバー限定でなくても出さない）', async () => {
    mocks.gateOpen.value = true
    const membersOnly = await mountList('team', true)
    await openForm(membersOnly)
    expect(roleOptions(membersOnly)).toEqual([t('role.MEMBER')])

    mocks.gateOpen.value = false
    const closed = await mountList('team', false)
    await openForm(closed)
    expect(roleOptions(closed)).toEqual([t('role.MEMBER')])
  })
})
