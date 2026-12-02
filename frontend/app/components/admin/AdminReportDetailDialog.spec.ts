import { afterEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import AdminReportDetailDialog from './AdminReportDetailDialog.vue'

/**
 * 詳細ダイアログの状態別ボタン（CMP-260924-0011 AC3・AC4）。
 * 対応中の非表示は unhide-content、解決済みは restore-content と区別し、
 * 0 件のメモと取得失敗を区別する。PrimeVue Dialog は body へ teleport されるため document から探す。
 */
const base = {
  id: 7,
  targetType: 'POST',
  reason: 'SPAM',
  description: null,
  createdAt: null,
  status: 'REVIEWING',
}

const mounted: Array<{ unmount: () => void }> = []

async function open(report: Record<string, unknown>, extra: Record<string, unknown> = {}) {
  const { $i18n } = useNuxtApp()
  await $i18n.setLocale('ja')
  const wrapper = await mountSuspended(AdminReportDetailDialog, {
    props: {
      visible: true,
      newNote: '',
      report: report as never,
      notes: [],
      statusSeverity: () => 'info',
      ...extra,
    },
  })
  mounted.push(wrapper)
  await new Promise((r) => setTimeout(r, 50))
  return wrapper
}
const q = (id: string) => document.body.querySelector(`[data-testid="${id}"]`) as HTMLButtonElement | null

afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
})

describe('状態ごとに出すボタン', () => {
  it('対応中・未非表示: 「非表示」だけ', async () => {
    await open({ ...base, contentHidden: false })
    expect(q('admin-report-hide-content')).not.toBeNull()
    expect(q('admin-report-unhide-content')).toBeNull()
    expect(q('admin-report-restore-content')).toBeNull()
  })

  it('対応中・非表示中: 「非表示を解除」（unhide-content 経路）だけ。復元は出さない', async () => {
    const onUnhideContent = vi.fn()
    const onRestoreContent = vi.fn()
    await open({ ...base, contentHidden: true }, { onUnhideContent, onRestoreContent })
    expect(q('admin-report-unhide-content')).not.toBeNull()
    expect(q('admin-report-hide-content')).toBeNull()
    expect(q('admin-report-restore-content')).toBeNull()
    expect(q('admin-report-hidden-badge')).not.toBeNull()
    q('admin-report-unhide-content')!.click()
    expect(onUnhideContent).toHaveBeenCalledWith(7)
    expect(onRestoreContent).not.toHaveBeenCalled()
  })

  it('解決済み: 「復元」（restore-content 経路）だけ', async () => {
    const onRestoreContent = vi.fn()
    await open({ ...base, status: 'RESOLVED', contentHidden: true }, { onRestoreContent })
    expect(q('admin-report-restore-content')).not.toBeNull()
    expect(q('admin-report-hide-content')).toBeNull()
    expect(q('admin-report-unhide-content')).toBeNull()
    q('admin-report-restore-content')!.click()
    expect(onRestoreContent).toHaveBeenCalledWith(7)
  })

  it('処理中（busy）はボタンを押せない', async () => {
    await open({ ...base, contentHidden: false }, { busy: true })
    expect(q('admin-report-hide-content')!.disabled).toBe(true)
  })
})

describe('メモの表示', () => {
  it('0 件は「メモがありません」、取得失敗はエラー表示（空表示に化けさせない）', async () => {
    await open({ ...base })
    expect(q('admin-report-notes-empty')).not.toBeNull()
    expect(q('admin-report-notes-error')).toBeNull()
    while (mounted.length) mounted.pop()!.unmount()
    await open({ ...base }, { notesError: true })
    expect(q('admin-report-notes-error')).not.toBeNull()
    expect(q('admin-report-notes-empty')).toBeNull()
  })

  it('null 列（報告日・メモ日時）でも落ちない', async () => {
    await open({ ...base }, { notes: [{ id: 1, note: 'メモA', createdAt: null }] })
    expect(document.body.textContent).toContain('メモA')
  })
})
