
import { describe, expect, it } from 'vitest'

import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ProjectMilestoneList from './ProjectMilestoneList.vue'
import type { MilestoneResponse } from '~/types/project'

mockNuxtImport('useProjectApi', () => () => ({}))
mockNuxtImport('useNotification', () => () => ({ success: () => {}, error: () => {}, warn: () => {} }))

/**
 * CMP-261105-1507: BE の JSON キーは `locked`（`isLocked` ではない）。
 * 旧実装は ms.isLocked（常に undefined）を LockedTodoBadge の Boolean prop に渡して Vue 警告を出し、
 * ロック表示・無効化も効いていなかった。
 */
function milestone(overrides: Partial<MilestoneResponse>): MilestoneResponse {
  return {
    id: 1,
    projectId: 1,
    title: 'M1',
    dueDate: null,
    sortOrder: 0,
    completed: false,
    completedAt: null,
    createdAt: '2026-01-01T00:00:00',
    updatedAt: '2026-01-01T00:00:00',
    progressRate: 0,
    locked: false,
    lockedByMilestoneId: null,
    lockedByMilestoneTitle: null,
    completionMode: 'AUTO',
    lockedTodoCount: 0,
    forceUnlocked: false,
    lockedAt: null,
    unlockedAt: null,
    ...overrides,
  }
}

const stubs = {
  Checkbox: { props: ['modelValue', 'disabled'], template: '<input type="checkbox" :disabled="disabled" />' },
  Tag: { props: ['value'], template: '<span class="tag">{{ value }}</span>' },
  Button: true,
  ProgressBar: true,
  CompletionModeToggle: true,
  TodoStatusLabelBadge: true,
}

describe('ProjectMilestoneList', () => {
  it('locked: true のマイルストーンはロック表示になり、チェックが無効になる', async () => {
    const w = await mountSuspended(ProjectMilestoneList, {
      props: { milestones: [milestone({ locked: true, lockedByMilestoneTitle: '前段' })], canEdit: true },
      global: { stubs, directives: { tooltip: {} } },
    })
    expect(w.text()).toContain('Locked')
    expect(w.find('input[type="checkbox"]').attributes('disabled')).toBeDefined()
  })

  it('locked: false のマイルストーンはロック表示にならない', async () => {
    const w = await mountSuspended(ProjectMilestoneList, {
      props: { milestones: [milestone({ locked: false })], canEdit: true },
      global: { stubs, directives: { tooltip: {} } },
    })
    expect(w.text()).not.toContain('Locked')
    expect(w.find('input[type="checkbox"]').attributes('disabled')).toBeUndefined()
  })

  // CMP-261230-1946: マイルストーンの完了は管理者・副管理者（個人は持ち主）だけ。一般メンバーは見るだけ。
  // 実物の Checkbox で確かめる（disabled・状態・名前が input まで届くこと）
  describe('完了チェックの権限', () => {
    async function mountReal(props: { canEdit: boolean; completing?: boolean; ms?: Partial<MilestoneResponse> }) {
      const w = await mountSuspended(ProjectMilestoneList, {
        props: { milestones: [milestone(props.ms ?? {})], canEdit: props.canEdit, completing: props.completing },
        global: { stubs: { ...stubs, Checkbox: false }, directives: { tooltip: {} } },
        // 文書に付いていないチェックボックスは click() しても change を出さない
        attachTo: document.body,
      })
      return { w, input: w.find<HTMLInputElement>('input[type="checkbox"]') }
    }

    it.each([false, true])('canEdit: false なら押せず、完了状態（%s）は見える', async (completed) => {
      const { w, input } = await mountReal({ canEdit: false, ms: { completed } })
      expect(input.element.disabled).toBe(true)
      expect(input.element.checked).toBe(completed)
      w.unmount()
    })

    it('canEdit: false なら押しても toggleComplete が出ない', async () => {
      const { w, input } = await mountReal({ canEdit: false })
      input.element.click()
      expect(w.emitted('toggleComplete')).toBeUndefined()
      w.unmount()
    })

    it('canEdit: true なら押せて toggleComplete が出る', async () => {
      const { w, input } = await mountReal({ canEdit: true })
      expect(input.element.disabled).toBe(false)
      input.element.click()
      expect(w.emitted('toggleComplete')).toHaveLength(1)
      expect(w.emitted('toggleComplete')![0]).toEqual([expect.objectContaining({ id: 1 })])
      w.unmount()
    })

    it('canEdit: true でもロック中は押せない', async () => {
      const { w, input } = await mountReal({ canEdit: true, ms: { locked: true } })
      expect(input.element.disabled).toBe(true)
      input.element.click()
      expect(w.emitted('toggleComplete')).toBeUndefined()
      w.unmount()
    })

    // 完了を取り消す API は無い。押せると完了が再送されて 409 になり、欄だけ外れて見える
    it.each([
      ['完了済み', { ms: { completed: true } }],
      ['完了の送信中', { completing: true }],
    ])('canEdit: true でも%sは押せない', async (_name, props) => {
      const { w, input } = await mountReal({ canEdit: true, ...props })
      expect(input.element.disabled).toBe(true)
      input.element.click()
      expect(w.emitted('toggleComplete')).toBeUndefined()
      w.unmount()
    })

    it('canEdit: false なら、完了にできる人の案内を1つ出し、全部のチェックから読み上げで結ぶ', async () => {
      const w = await mountSuspended(ProjectMilestoneList, {
        props: { milestones: [milestone({ id: 1 }), milestone({ id: 2, completed: true })], canEdit: false },
        global: { stubs: { ...stubs, Checkbox: false }, directives: { tooltip: {} } },
      })
      const notices = w.findAll('[data-testid="milestone-complete-notice"]')
      expect(notices).toHaveLength(1)
      expect(notices[0]!.text()).toBe(w.vm.$t('project.milestone_complete_notice'))
      const id = notices[0]!.attributes('id')
      expect(id).toBeTruthy()
      expect(w.findAll('input[type="checkbox"]').map(input => input.attributes('aria-describedby'))).toEqual([id, id])
    })

    it.each([
      ['canEdit: true', { canEdit: true, milestones: [milestone({})] }],
      ['マイルストーンが0件', { canEdit: false, milestones: [] }],
    ])('%s なら案内を出さない', async (_name, props) => {
      const w = await mountSuspended(ProjectMilestoneList, { props, global: { stubs: { ...stubs, Checkbox: false }, directives: { tooltip: {} } } })
      expect(w.find('[data-testid="milestone-complete-notice"]').exists()).toBe(false)
      expect(w.find('[aria-describedby]').exists()).toBe(false)
    })

    it.each([true, false])('チェックの読み上げ名に題名が入る（canEdit: %s）', async (canEdit) => {
      const { w, input } = await mountReal({ canEdit, ms: { title: '会場を決める' } })
      const label = input.attributes('aria-label')
      expect(label).toContain('会場を決める')
      expect(label).toBe(w.vm.$t('project.milestone_complete_aria', { title: '会場を決める' }))
      w.unmount()
    })
  })
})
