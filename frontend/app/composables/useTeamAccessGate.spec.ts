// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { useTeamAccessGate } from './useTeamAccessGate'

const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  error: vi.fn(),
  route: { path: '/teams/a/files', query: {}, hash: '' },
}))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.error }))
mockNuxtImport('useRoute', () => () => mocks.route)

function mountGate(slug = ref('a')) {
  let gate!: ReturnType<typeof useTeamAccessGate>
  const wrapper = mount(defineComponent({
    setup() {
      gate = useTeamAccessGate(slug)
      return () => h('div')
    },
  }))
  return { gate, wrapper }
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
})

describe('useTeamAccessGate（CMP-261124-0159 PR-F1 / AC-0159-88。403 の理由表示 AC-0159-86・87 は取り下げ）', () => {
  it('200 は ok になりチームを返す', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    const { gate } = mountGate()
    expect(gate.state.value).toBe('loading')
    await flushPromises()
    expect(gate.state.value).toBe('ok')
    expect(gate.team.value?.numericId).toBe(7)
    expect(mocks.error).not.toHaveBeenCalled()
  })

  it('403 は 404 と同じ notFound になり、トーストを出さずチームを保持せず、slug 移転の解決もしない', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 403 } })
    const { gate } = mountGate()
    await flushPromises()
    expect(gate.state.value).toBe('notFound')
    expect(gate.team.value).toBeNull()
    expect(mocks.error).not.toHaveBeenCalled()
    expect(mocks.resolve).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalled()
  })

  it('404 で slug 移転が無ければ notFound になり、トーストを出さない', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 404 } })
    const { gate } = mountGate()
    await flushPromises()
    expect(gate.state.value).toBe('notFound')
    expect(mocks.error).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalled()
  })

  it('404 で slug が移転済みなら新 slug へ 301 replace 遷移し notFound にしない', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 404 } })
    mocks.resolve.mockResolvedValue({ status: 'MOVED', canonicalSlug: 'b' })
    const { gate } = mountGate()
    await flushPromises()
    expect(mocks.navigate).toHaveBeenCalledExactlyOnceWith(
      { path: '/teams/b/files', query: {}, hash: '' },
      { redirectCode: 301, replace: true },
    )
    expect(gate.state.value).not.toBe('notFound')
  })

  it('5xx は error になり既存のエラー処理（トースト）を 1 回だけ呼ぶ', async () => {
    mocks.getTeam.mockRejectedValue({ response: { status: 503 } })
    const { gate } = mountGate()
    await flushPromises()
    expect(gate.state.value).toBe('error')
    expect(mocks.error).toHaveBeenCalledTimes(1)
  })

  it('再取得（retry）で error から ok に回復できる', async () => {
    mocks.getTeam.mockRejectedValueOnce({ response: { status: 503 } })
    mocks.getTeam.mockResolvedValueOnce({ data: { id: 'a', numericId: 7 } })
    const { gate } = mountGate()
    await flushPromises()
    await gate.load()
    expect(gate.state.value).toBe('ok')
  })
})

describe('useTeamAccessGate の onOk（CMP-261124-0159 PR-F2a）', () => {
  function mountWithOnOk(fn: () => void) {
    return mount(defineComponent({
      setup() {
        const gate = useTeamAccessGate(ref('a'))
        gate.onOk(fn)
        return () => h('div')
      },
    }))
  }

  it('200 になってから 1 回だけ呼ぶ（判定中は呼ばない）', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    const fn = vi.fn()
    mountWithOnOk(fn)
    expect(fn).not.toHaveBeenCalled()
    await flushPromises()
    expect(fn).toHaveBeenCalledTimes(1)
  })

  it.each([403, 404, 500])('%i では呼ばない', async (status) => {
    mocks.getTeam.mockRejectedValue({ response: { status } })
    const fn = vi.fn()
    mountWithOnOk(fn)
    await flushPromises()
    expect(fn).not.toHaveBeenCalled()
  })
})

describe('親子ページでも判定は毎回行う（CMP-261124-0159 PR-F2d: 親の過去の ok を使い回さない）', () => {
  /** shifts.vue（親）→ shifts/[scheduleId]/*（子）。子は親の NuxtPage として、親が ok の間にだけ描かれる。 */
  function mountParentChild() {
    const showChild = ref(false)
    const body = vi.fn()
    let parentGate!: ReturnType<typeof useTeamAccessGate>
    let childGate!: ReturnType<typeof useTeamAccessGate>
    const Child = defineComponent({
      setup() {
        childGate = useTeamAccessGate(ref('a'))
        childGate.onOk(body)
        return () => (childGate.state.value === 'notFound' ? h('i', { 'data-testid': 'not-found' }) : h('span', { 'data-testid': 'child-body' }))
      },
    })
    const wrapper = mount(defineComponent({
      setup() {
        parentGate = useTeamAccessGate(ref('a'))
        return () => (parentGate.state.value === 'ok' && showChild.value ? h(Child) : h('div'))
      },
    }))
    return { wrapper, showChild, body, parent: () => parentGate, child: () => childGate }
  }

  it('親 ok → 閲覧権限を失う → 同じタブで子へ遷移: 子が再判定し、notFound で本文 API（onOk）は 0 回', async () => {
    mocks.getTeam.mockResolvedValueOnce({ data: { id: 'a', numericId: 7 } }) // 親の判定（権限あり）
    const { wrapper, showChild, body, child } = mountParentChild()
    await flushPromises()
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)

    // 親を開いたまま閲覧権限を失い、子へ遷移する
    mocks.getTeam.mockRejectedValueOnce({ response: { status: 403 } })
    showChild.value = true
    await flushPromises()

    expect(mocks.getTeam).toHaveBeenCalledTimes(2) // 子は自分で再判定した
    expect(child().state.value).toBe('notFound')
    expect(child().team.value).toBeNull()
    expect(body).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="not-found"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="child-body"]').exists()).toBe(false)
  })

  it('親 ok → 権限は維持 → 子へ遷移: 子も自分で判定し（計 2 回）、ok のときだけ本文（onOk）が走る', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    const { showChild, body, child } = mountParentChild()
    await flushPromises()
    showChild.value = true
    await flushPromises()
    expect(mocks.getTeam).toHaveBeenCalledTimes(2)
    expect(child().state.value).toBe('ok')
    expect(child().team.value?.numericId).toBe(7)
    expect(body).toHaveBeenCalledTimes(1)
  })
})
