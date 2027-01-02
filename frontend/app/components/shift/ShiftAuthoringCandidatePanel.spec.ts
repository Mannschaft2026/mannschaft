import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ShiftAuthoringCandidatePanel from './ShiftAuthoringCandidatePanel.vue'

describe('候補希望表示', () => {
  it('枠・日単位・曜日既定と備考を併記し、氏名不明でもIDを名前として出さない', async () => {
    const wrapper = await mountSuspended(ShiftAuthoringCandidatePanel, { props: {
      candidates: [{ userId: 98765, displayName: null, slotPreferences: [{ slotId: 1, preference: 'PREFERRED', note: '20時から可', startTime: '20:00:00', endTime: '02:00:00', endsNextDay: true }], dayPreference: { preference: 'AVAILABLE', note: '日単位備考' }, defaultAvailability: null }],
      loading: false,
    } })
    expect(wrapper.text()).toContain('20:00')
    expect(wrapper.text()).toContain('02:00')
    expect(wrapper.text()).toContain('20時から可')
    expect(wrapper.text()).toContain('日単位備考')
    expect(wrapper.text()).not.toContain('98765')
    expect(wrapper.find('[data-testid="candidate-next-day"]').exists()).toBe(true)
  })
  it('保存済みの終日と休み希望・未設定を区別し氏名を表示する', async () => {
    const wrapper = await mountSuspended(ShiftAuthoringCandidatePanel, { props: {
      candidates: [{ userId: 1, displayName: 'Sato', slotPreferences: [], dayPreference: null, defaultAvailability: { startTime: '00:00:00', endTime: '23:59:00', preference: 'ABSOLUTE_REST', note: '休みの理由' } }], loading: false,
    } })
    expect(wrapper.text()).toContain('Sato')
    expect(wrapper.text()).toContain('All day')
    expect(wrapper.text()).toContain('Not set')
    expect(wrapper.text()).toContain('休みの理由')
    expect(wrapper.text()).not.toContain('00:00')
  })
  it('失敗は空状態と区別し再試行できる', async () => {
    const wrapper = await mountSuspended(ShiftAuthoringCandidatePanel, { props: { candidates: [], error: new Error('SQL internal'), loading: false } })
    expect(wrapper.text()).not.toContain('SQL internal')
    await wrapper.get('[data-testid="candidate-error-retry"]').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)
  })
})
