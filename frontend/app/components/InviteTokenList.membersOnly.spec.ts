// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import InviteTokenList from './InviteTokenList.vue'
import en from '~/locales/en/common.json'
import ja from '~/locales/ja/common.json'
import zh from '~/locales/zh/common.json'
import ko from '~/locales/ko/common.json'
import es from '~/locales/es/common.json'
import de from '~/locales/de/common.json'

// CMP-261124-0159 AC-0159-60d: メンバー限定のチームでは招待のロール選択に SUPPORTER を出さない。
const messages = { ja, en, zh, ko, es, de }
// createI18n は messages の値を書き換える（AST 化）ため、期待文言は t() で取る。
const t = createI18n({ legacy: false, locale: 'en', messages: structuredClone({ ja, en, zh, ko, es, de }) }).global.t
const mocks = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn(), confirmRequire: vi.fn() }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: mocks.confirmRequire }) }))
vi.stubGlobal('useConfirm', () => ({ require: mocks.confirmRequire }))
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => mocks }))
vi.mock('~/composables/useInviteTokenApi', () => ({ useInviteTokenApi: () => ({ downloadInviteTokenPdf: vi.fn() }) }))
const fmt = { formatDate: (v: string) => v, formatDateTime: (v: string) => v, formatDateTimeSeconds: (v: string) => v }
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => fmt }))
// CMP-261010-1128 AC-1128-38: 発行 UI は閉鎖中に SUPPORTER を出さない（閉鎖の判定は useExtendedScopeOpen）。
// 本 spec は開放中の従来の挙動を見るので開にしておく（閉鎖中は InviteTokenList.cmp1128.spec.ts）。
vi.mock('~/composables/useRouteAvailability', async (importOriginal) => {
  const { computed } = await import('vue')
  return { ...(await importOriginal<Record<string, unknown>>()), useExtendedScopeOpen: () => computed(() => true) }
})
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => true))
vi.stubGlobal('useApi', () => mocks.api)
vi.stubGlobal('useNotification', () => mocks)
vi.stubGlobal('useInviteTokenApi', () => ({ downloadInviteTokenPdf: vi.fn() }))
vi.stubGlobal('useDatetime', () => fmt)
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('onMounted', onMounted)

async function mountList(membersOnly: boolean) {
  const wrapper = mount(InviteTokenList, {
    props: { scopeType: 'team', scopeId: 'team-a', membersOnly },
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
          template: '<select><option v-for="o in options" :key="String(o.value)">{{ o.label }}</option></select>',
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

describe('招待のロール選択とメンバー限定（AC-0159-60d）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.api.mockReset().mockResolvedValue({ data: [] })
  })

  it('メンバー限定のチームでは SUPPORTER の選択肢が無く、案内を出す', async () => {
    const wrapper = await mountList(true)
    await openForm(wrapper)
    const options = wrapper.findAll('option').map(o => o.text())
    expect(options).toContain(t('role.MEMBER'))
    expect(options).not.toContain(t('role.SUPPORTER'))
    expect(wrapper.find('[data-testid="invite-supporter-disabled"]').text()).toBe(t('team_visibility.supporterInviteDisabled'))
  })

  it('公開側のチームでは従来どおり SUPPORTER を選べる', async () => {
    const wrapper = await mountList(false)
    await openForm(wrapper)
    const options = wrapper.findAll('option').map(o => o.text())
    expect(options).toContain(t('role.SUPPORTER'))
    expect(wrapper.find('[data-testid="invite-supporter-disabled"]').exists()).toBe(false)
  })

  it('API 直叩きで 403 TEAM_073 が返れば BE の文言をトーストに出す', async () => {
    const wrapper = await mountList(false)
    mocks.api.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'TEAM_073', message: 'メンバー限定のチームにはサポーターを追加できません' } } })
    await openForm(wrapper)
    await wrapper.findAll('button').find(b => b.text() === t('button.create'))?.trigger('click')
    await flushPromises()
    expect(mocks.error).toHaveBeenCalledWith('メンバー限定のチームにはサポーターを追加できません')
  })
})
