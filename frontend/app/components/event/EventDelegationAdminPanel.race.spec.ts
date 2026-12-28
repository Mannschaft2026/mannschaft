import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { EventDelegationListResponse } from '~/types/event'
import EventDelegationAdminPanel from './EventDelegationAdminPanel.vue'

const { fetchDelegations, proxyCheckin } = vi.hoisted(() => ({
  fetchDelegations: vi.fn(),
  proxyCheckin: vi.fn(),
}))
mockNuxtImport('useEventDelegationApi', () => () => ({ fetchDelegations, proxyCheckin }))

function deferred() {
  let resolve!: (value: { data: EventDelegationListResponse }) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<{ data: EventDelegationListResponse }>((yes, no) => {
    resolve = yes
    reject = no
  })
  return { promise, resolve, reject }
}
const response = (name: string, eventId: number) => ({
  data: {
    delegations: [{
      id: name,
      eventId,
      delegatorId: 1,
      delegatorName: name,
      delegateId: 2,
      delegateName: name,
      status: 'ACCEPTED' as const,
      reason: null,
      proxyVoteSessionId: null,
      proxyDelegationId: null,
      reviewedAt: null,
      createdAt: '',
    }],
    total: 1,
    page: 0,
    size: 20,
  },
})

async function panel() {
  return mountSuspended(EventDelegationAdminPanel, {
    props: { scopeType: 'team', scopeId: '1', eventId: 1 },
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        DelegationListItem: {
          props: ['item'],
          template: '<div>{{ item.delegatorName }}</div>',
        },
        Button: { template: '<button>checkin</button>' },
        Paginator: {
          name: 'Paginator',
          template: '<button @click="$emit(\'page\', { page: 1 })">next</button>',
        },
        DashboardErrorState: { template: '<div>load-error</div>' },
      },
    },
  })
}

describe('代理出席のイベント切替', () => {
  beforeEach(() => {
    fetchDelegations.mockReset()
    proxyCheckin.mockReset()
  })

  it('イベント切替後は新しいイベントを読み込み、古い遅延応答を表示しない', async () => {
    const old = deferred()
    const current = deferred()
    fetchDelegations.mockReturnValueOnce(old.promise).mockReturnValueOnce(current.promise)
    const wrapper = await panel()
    await wrapper.setProps({ eventId: 2 })
    expect(fetchDelegations).toHaveBeenLastCalledWith(2, 0, 20)
    current.resolve(response('新イベント', 2))
    await flushPromises()
    old.resolve(response('旧イベント', 1))
    await flushPromises()
    expect(wrapper.text()).toContain('新イベント')
    expect(wrapper.text()).not.toContain('旧イベント')
  })

  it('旧応答が先に完了しても新しい要求の読込中表示を維持する', async () => {
    const old = deferred()
    const current = deferred()
    fetchDelegations.mockReturnValueOnce(old.promise).mockReturnValueOnce(current.promise)
    const wrapper = await panel()
    await wrapper.setProps({ eventId: 2 })
    old.resolve(response('旧イベント', 1))
    await flushPromises()
    expect(wrapper.text()).toContain('button.loading')
    expect(wrapper.text()).not.toContain('旧イベント')
    current.resolve(response('新イベント', 2))
    await flushPromises()
    expect(wrapper.text()).toContain('新イベント')
  })

  it('改ページ後にイベントを切り替えると先頭ページから取得する', async () => {
    fetchDelegations
      .mockResolvedValueOnce({ data: { ...response('最初', 1).data, total: 21 } })
      .mockResolvedValueOnce({
        data: { ...response('次ページ', 1).data, total: 21, page: 1 },
      })
      .mockResolvedValueOnce(response('別イベント', 2))
    const wrapper = await panel()
    await flushPromises()
    await wrapper.getComponent({ name: 'Paginator' }).vm.$emit('page', { page: 1 })
    await flushPromises()
    expect(fetchDelegations).toHaveBeenLastCalledWith(1, 1, 20)
    await wrapper.setProps({ eventId: 2 })
    await flushPromises()
    expect(fetchDelegations).toHaveBeenLastCalledWith(2, 0, 20)
    expect(fetchDelegations).toHaveBeenCalledTimes(3)
  })

  it('切替前のチェックイン失敗は元イベントに戻っても表示しない', async () => {
    let reject!: (reason: unknown) => void
    proxyCheckin.mockReturnValueOnce(new Promise((_, fail) => {
      reject = fail
    }))
    fetchDelegations
      .mockResolvedValueOnce(response('最初', 1))
      .mockResolvedValueOnce(response('別イベント', 2))
      .mockResolvedValueOnce(response('戻ったイベント', 1))
    const wrapper = await panel()
    await flushPromises()
    await wrapper.get('button').trigger('click')
    await wrapper.setProps({ eventId: 2 })
    await flushPromises()
    await wrapper.setProps({ eventId: 1 })
    await flushPromises()
    reject(new Error('旧操作の失敗'))
    await flushPromises()
    expect(wrapper.text()).toContain('戻ったイベント')
    expect(wrapper.text()).not.toContain('error.unknown')
  })

  it('古い失敗が新イベントの表示を上書きしない', async () => {
    const old = deferred()
    const current = deferred()
    fetchDelegations.mockReturnValueOnce(old.promise).mockReturnValueOnce(current.promise)
    const wrapper = await panel()
    await wrapper.setProps({ eventId: 2 })
    current.resolve(response('新イベント', 2))
    await flushPromises()
    old.reject(new Error('古い要求の失敗'))
    await flushPromises()
    expect(wrapper.text()).toContain('新イベント')
    expect(wrapper.text()).not.toContain('load-error')
  })
})
