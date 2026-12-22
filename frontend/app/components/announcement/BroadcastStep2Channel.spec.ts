// @vitest-environment happy-dom
// CMP-261207-0832: ブログ記事チャネルは、スコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）にだけ出す。
// チーム・組織のブログへ直接書けるのはスコープ管理者だけで、それ以外が選ぶと送信時に BE の書込の門で 403 になるため。
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import BroadcastStep2Channel from '~/components/announcement/BroadcastStep2Channel.vue'
import type { WizardFormState } from '~/types/announcement_broadcast'

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))

const form = { selectedChannel: null } as unknown as WizardFormState

function mountStep(props: Record<string, unknown>) {
  return mount(BroadcastStep2Channel, {
    props: { modelValue: form, ...props },
    global: { stubs: { Button: { template: '<button />' } }, mocks: { $t: (k: string) => k } },
  })
}

describe('BroadcastStep2Channel のブログ記事チャネル（CMP-261207-0832）', () => {
  it('スコープ管理者にはブログ記事チャネルを出す', () => {
    const wrapper = mountStep({ canPostBlog: true })
    expect(wrapper.find('[data-testid="broadcast-channel-BLOG_POST"]').exists()).toBe(true)
  })

  it('スコープ管理者でなければブログ記事チャネルを出さない（他のチャネルは出す）', () => {
    const wrapper = mountStep({ canPostBlog: false })
    expect(wrapper.find('[data-testid="broadcast-channel-BLOG_POST"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="broadcast-channel-BULLETIN_THREAD"]').exists()).toBe(true)
  })

  it('権限が渡されないときは出さない（fail closed）', () => {
    const wrapper = mountStep({})
    expect(wrapper.find('[data-testid="broadcast-channel-BLOG_POST"]').exists()).toBe(false)
  })
})
