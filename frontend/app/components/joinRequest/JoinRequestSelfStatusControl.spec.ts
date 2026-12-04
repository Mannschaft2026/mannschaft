import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { JoinRequestUiStatus } from '~/composables/useJoinRequestApi'
import JoinRequestSelfStatusControl from './JoinRequestSelfStatusControl.vue'

/**
 * 自分の参加申請の状態表示・取消（CMP-260909-1033）。
 * 取消は「取り消す → 確認」の2段階で、確認しない限り withdraw を発火しない。
 */
const stubs = {
  Button: {
    props: ['label', 'loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
  },
}

async function mountControl(status: JoinRequestUiStatus) {
  return mountSuspended(JoinRequestSelfStatusControl, {
    props: { status, loading: false, withdrawLoading: false },
    global: { stubs },
  })
}

describe('JoinRequestSelfStatusControl', () => {
  it('PENDING では取消ボタンが出て、確認してはじめて withdraw を発火する', async () => {
    const wrapper = await mountControl('PENDING')
    expect(wrapper.find('[data-testid="join-request-apply-button"]').exists()).toBe(false)

    await wrapper.find('[data-testid="join-request-withdraw-button"]').trigger('click')
    expect(wrapper.emitted('withdraw')).toBeUndefined()
    expect(wrapper.find('[data-testid="join-request-withdraw-confirm"]').exists()).toBe(true)

    await wrapper.find('[data-testid="join-request-withdraw-confirm-button"]').trigger('click')
    expect(wrapper.emitted('withdraw')).toHaveLength(1)
  })

  it('確認を「やめる」で閉じると withdraw は発火せず、取消ボタンへ戻る', async () => {
    const wrapper = await mountControl('PENDING')
    await wrapper.find('[data-testid="join-request-withdraw-button"]').trigger('click')
    await wrapper.find('[data-testid="join-request-withdraw-cancel-button"]').trigger('click')

    expect(wrapper.emitted('withdraw')).toBeUndefined()
    expect(wrapper.find('[data-testid="join-request-withdraw-button"]').exists()).toBe(true)
  })

  it('WITHDRAWN では取り消した旨を表示し、再申請ボタンは有効', async () => {
    const wrapper = await mountControl('WITHDRAWN')
    expect(wrapper.find('[data-testid="join-request-withdrawn"]').exists()).toBe(true)
    const apply = wrapper.find('[data-testid="join-request-apply-button"]')
    expect(apply.exists()).toBe(true)
    expect(apply.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="join-request-withdraw-button"]').exists()).toBe(false)
  })

  it.each(['APPROVED', 'REJECTED', 'NONE', 'UNKNOWN', 'LOADING', 'ERROR'] as const)(
    '%s では取消ボタンを出さない',
    async (status) => {
      const wrapper = await mountControl(status)
      expect(wrapper.find('[data-testid="join-request-withdraw-button"]').exists()).toBe(false)
    },
  )
})
