// @vitest-environment node
import { describe, expect, it } from 'vitest'
import { applyProjectEdit, countMilestones, normalizeProjectDetail, toProgressPercent, toProjectEditForm } from './projectDetail'
import type { ProjectDetailResponse } from '~/types/project'

/**
 * CMP-261105-1507: プロジェクト詳細・一覧の表示値の回帰テスト。
 * BE の progressRate は 0〜100 の百分率（ProjectRepository.recalculateProgress の `* 100.0`）。
 */
describe('toProgressPercent', () => {
  it('百分率をそのまま四捨五入する（33.33 は 33、100 倍しない）', () => {
    expect(toProgressPercent(33.33)).toBe(33)
    expect(toProgressPercent(50)).toBe(50)
    expect(toProgressPercent(100)).toBe(100)
  })

  it('未設定・不正値は 0、範囲外は 0〜100 に丸める', () => {
    expect(toProgressPercent(null)).toBe(0)
    expect(toProgressPercent(undefined)).toBe(0)
    expect(toProgressPercent(Number.NaN)).toBe(0)
    expect(toProgressPercent(250)).toBe(100)
    expect(toProgressPercent(-5)).toBe(0)
  })
})

describe('countMilestones', () => {
  it('詳細 API の配列（各要素に completed）から完了数と総数を数える', () => {
    expect(countMilestones([{ completed: true }, { completed: false }, { completed: true }])).toEqual({
      total: 3,
      completed: 2,
    })
  })

  it('一覧 API の集計形 {total, completed} もそのまま読める', () => {
    expect(countMilestones({ total: 4, completed: 1 })).toEqual({ total: 4, completed: 1 })
  })

  it('空・未設定は 0/0', () => {
    expect(countMilestones([])).toEqual({ total: 0, completed: 0 })
    expect(countMilestones(undefined)).toEqual({ total: 0, completed: 0 })
  })
})

const detail: ProjectDetailResponse = {
  id: 7,
  meta: { status: 'ACTIVE', visibility: 'TEAM' },
  content: { title: '春の大会', description: null, emoji: '🏆', color: '#3B82F6' },
  schedule: { dueDate: '2026-12-01', daysRemaining: 26 },
  progress: { progressRate: 33.33, totalTodos: 3, completedTodos: 1 },
  milestones: [
    { id: 1, title: 'a', dueDate: null, completed: true, completedAt: null, progressRate: 100, totalTodos: 1, completedTodos: 1, sortOrder: 0 },
    { id: 2, title: 'b', dueDate: null, completed: false, completedAt: null, progressRate: 0, totalTodos: 2, completedTodos: 0, sortOrder: 1 },
  ],
  unassignedTodos: { total: 0, completed: 0 },
  audit: { createdBy: { id: 1, displayName: '管理者' } },
}

describe('normalizeProjectDetail', () => {
  it('ネスト形の詳細を画面用のフラット形にし、進捗は百分率のまま、マイルストーンは件数にする', () => {
    const view = normalizeProjectDetail(detail)
    expect(view.title).toBe('春の大会')
    expect(view.status).toBe('ACTIVE')
    expect(view.progressRate).toBe(33.33)
    expect(view.totalTodos).toBe(3)
    expect(view.completedTodos).toBe(1)
    expect(view.milestones).toEqual({ total: 2, completed: 1 })
    expect(view.dueDate).toBe('2026-12-01')
  })

  it('説明を保持する（未設定は null のまま）', () => {
    const description = '1行目 <b>&"\n2行目'
    expect(normalizeProjectDetail({ ...detail, content: { ...detail.content, description } }).description).toBe(description)
    expect(normalizeProjectDetail(detail).description).toBeNull()
  })
})

/** CMP-261231-1514: PUT は全項目を置き換えるので、編集欄には今の値をすべて入れる。 */
describe('toProjectEditForm', () => {
  it('編集欄の全項目に今の値を入れ、公開範囲と状態は含めない', () => {
    const view = normalizeProjectDetail({ ...detail, content: { ...detail.content, description: '説明\n2行目' } })
    expect(toProjectEditForm(view)).toStrictEqual({
      title: '春の大会',
      description: '説明\n2行目',
      emoji: '🏆',
      color: '#3B82F6',
      dueDate: '2026-12-01',
    })
  })

  it('未設定の項目は送らず、未設定のまま残す', () => {
    const view = normalizeProjectDetail({
      ...detail,
      content: { title: '名前だけ', description: null, emoji: null, color: null },
      schedule: { dueDate: null, daysRemaining: null },
    })
    expect(JSON.parse(JSON.stringify(toProjectEditForm(view)))).toStrictEqual({ title: '名前だけ' })
  })
})

/** 保存の直後の読み直しに失敗しても、画面が古い値へ戻らないようにする。 */
describe('applyProjectEdit', () => {
  const view = normalizeProjectDetail({ ...detail, content: { ...detail.content, description: '前の説明' } })

  it('保存した値を反映し、編集欄に無い値は保つ', () => {
    const form = { title: '新題名', description: '新しい説明', emoji: '🎯', color: '#EF4444', dueDate: '2027-01-31' }
    expect(applyProjectEdit(view, form)).toStrictEqual({ ...view, ...form, daysRemaining: null })
  })

  it('期限が同じなら残り日数は保つ', () => {
    expect(applyProjectEdit(view, { ...toProjectEditForm(view), title: '新題名' })).toStrictEqual({ ...view, title: '新題名' })
  })

  it('送らなかった項目は BE と同じく未設定になり、空にした期限も未設定になる', () => {
    const applied = applyProjectEdit(view, { title: '名前だけ', dueDate: '' })
    expect(applied).toMatchObject({ title: '名前だけ', description: null, emoji: null, color: null, dueDate: null })
  })

  it('空にした説明は空のまま反映する', () => {
    expect(applyProjectEdit(view, { title: 'P', description: '' }).description).toBe('')
  })
})
