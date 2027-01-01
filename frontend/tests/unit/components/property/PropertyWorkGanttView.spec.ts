import { describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import PropertyWorkGanttView from '~/components/property/PropertyWorkGanttView.vue'
import type { PropertyWorkPackageSummaryResponse } from '~/types/property'

/**
 * CMP-261229-1251: BE は題名を平文で返す。frappe-gantt は task.name を innerHTML に入れるため、
 * 実物の frappe-gantt（モックしない）でバー名とクリック時ポップアップに文字として出ることを確かめる。
 */
const TITLE = 'C & D <img src=x onerror="alert(1)"> \'q\' &amp;'

const pkg: PropertyWorkPackageSummaryResponse = {
  id: 7,
  workType: 'REPAIR',
  title: TITLE,
  status: 'PLANNED',
  plannedStartDate: '2026-12-01',
  plannedEndDate: '2026-12-20',
  canViewAmount: true,
} as PropertyWorkPackageSummaryResponse

describe('PropertyWorkGanttView', () => {
  it('HTML を含む題名がバー名とポップアップの両方で文字として表示される', async () => {
    const wrapper = await mountSuspended(PropertyWorkGanttView, {
      props: { packages: [pkg] },
    })
    const root = wrapper.element as HTMLElement
    const label = await vi.waitFor(() => {
      const el = root.querySelector('.bar-label')
      expect(el).not.toBeNull()
      return el!
    })
    expect.soft(label.textContent).toBe(TITLE)
    expect.soft(root.querySelector('img')).toBeNull()

    root.querySelector('.bar-wrapper')!.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
    const popupTitle = root.querySelector('.popup-wrapper .title')
    expect.soft(popupTitle?.textContent).toBe(TITLE)
    expect.soft(root.querySelector('img')).toBeNull()
    expect(wrapper.emitted('select')).toBeUndefined()
    wrapper.unmount()
  })
})
