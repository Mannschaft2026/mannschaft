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

describe('親子ページでの判定結果の共有（CMP-261124-0159 PR-F2d: シフトの親子ページで同じチーム詳細を再取得しない）', () => {
  function mountParentChild(childSlug = () => 'a') {
    let parentGate!: ReturnType<typeof useTeamAccessGate>
    let childGate!: ReturnType<typeof useTeamAccessGate>
    const Child = defineComponent({
      setup() {
        childGate = useTeamAccessGate(childSlug)
        return () => h('span')
      },
    })
    const Parent = defineComponent({
      setup() {
        parentGate = useTeamAccessGate(ref('a'))
        // 親が ok になって初めて子を描く（shifts.vue の <template v-else> 内の NuxtPage と同じ）
        return () => (parentGate.state.value === 'ok' ? h(Child) : h('div'))
      },
    })
    const wrapper = mount(Parent)
    return { wrapper, parent: () => parentGate, child: () => childGate }
  }

  it('親が ok なら子は親の判定結果（numericId）を再利用し、getTeam は 1 回だけ', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    const { child } = mountParentChild()
    await flushPromises()
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
    expect(child().state.value).toBe('ok')
    expect(child().team.value?.numericId).toBe(7)
  })

  it('子の onOk は再利用した ok で即時に走る（本文の初回取得が遅れない）', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    const body = vi.fn()
    const Child = defineComponent({
      setup() {
        useTeamAccessGate(ref('a')).onOk(body)
        return () => h('span')
      },
    })
    let parentGate!: ReturnType<typeof useTeamAccessGate>
    mount(defineComponent({
      setup() {
        parentGate = useTeamAccessGate(ref('a'))
        return () => (parentGate.state.value === 'ok' ? h(Child) : h('div'))
      },
    }))
    await flushPromises()
    expect(body).toHaveBeenCalledTimes(1)
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
  })

  it('子の slug が親と違えば再利用せず、その slug で取得する', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    mountParentChild(() => 'b')
    await flushPromises()
    expect(mocks.getTeam).toHaveBeenCalledTimes(2)
    expect(mocks.getTeam).toHaveBeenLastCalledWith('b')
  })

  it('親が ok でない（単独で開かれた）ときは従来どおり自分で取得する', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 7 } })
    const { child } = mountGateAlone()
    await flushPromises()
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
    expect(child.state.value).toBe('ok')
  })
})

function mountGateAlone() {
  const { gate } = mountGate()
  return { child: gate }
}
