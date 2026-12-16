import { describe, it, expect, beforeEach, vi } from 'vitest'
import { defineComponent, h, ref, type Ref } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import {
  BUDGET_ADMIN_PERMISSION,
  BUDGET_VIEW_PERMISSION,
  canViewBudgetWith,
  hasBudgetViewPermission,
} from '~/composables/shift/useShiftBudgetAdminAccess'

/**
 * CMP-261121-2127: 予算管理（/admin/shift-budget/*）の入口ガード。
 * BE（ShiftBudgetSummaryService#hasOrgPermission）は「組織に在籍し BUDGET_VIEW を持つ」利用者を通す。
 * 組織ロール（DEPUTY_ADMIN 以上）では判定しない。
 *
 * テストケース一覧:
 *  SBG-001: BUDGET_VIEW を持つ → ready=true・戻さない（ロールが MEMBER でも通る）
 *  SBG-002: BUDGET_VIEW を持たない（例: DEPUTY_ADMIN だが権限なし）→ ready=false・戻す
 *  SBG-003: 他テナント（slug が解決できない）→ 戻す
 *  SBG-004: 権限の取得失敗 → 権限ありに倒さない（戻す）
 *  SBG-005: 組織スコープ以外（個人）は対象外 → ready=true・ensureLoaded を呼ばない
 *  SBG-006: 純関数 hasBudgetViewPermission / canViewBudgetWith の三様（権限あり／なし／他組織の権限）
 */

const navigateToMock = vi.hoisted(() => vi.fn())
mockNuxtImport('navigateTo', () => navigateToMock)

async function settle() {
  await new Promise((r) => setTimeout(r, 0))
  await new Promise((r) => setTimeout(r, 0))
}

async function run(access: { canViewBudget: Ref<boolean>; ensureLoaded: () => Promise<void> }) {
  let ready!: Ref<boolean>
  const C = defineComponent({
    setup() {
      ready = useShiftBudgetViewGuard(access).ready
      return () => h('div')
    },
  })
  await mountSuspended(C)
  await settle()
  return ready
}

beforeEach(() => {
  navigateToMock.mockReset()
  useScopeStore().setOrganizationScope(10, '組織')
})

describe('useShiftBudgetViewGuard', () => {
  it('SBG-001: BUDGET_VIEW を持てば通す', async () => {
    const ensureLoaded = vi.fn().mockResolvedValue(undefined)
    const ready = await run({ canViewBudget: ref(true), ensureLoaded })
    expect(ready.value).toBe(true)
    expect(ensureLoaded).toHaveBeenCalledTimes(1)
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('SBG-002: BUDGET_VIEW を持たなければダッシュボードへ戻す', async () => {
    const ready = await run({ canViewBudget: ref(false), ensureLoaded: async () => undefined })
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('SBG-003: 他テナント（slug 未解決で canViewBudget=false）なら戻す', async () => {
    useScopeStore().setOrganizationScope(999, '他組織')
    const ready = await run({ canViewBudget: ref(false), ensureLoaded: async () => undefined })
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('SBG-004: 権限の取得失敗は権限ありに倒さない', async () => {
    const ready = await run({
      canViewBudget: ref(true),
      ensureLoaded: async () => {
        throw new Error('network')
      },
    })
    expect(ready.value).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/dashboard')
  })

  it('SBG-005: 個人スコープは対象外（ページ自身の案内に任せる）', async () => {
    useScopeStore().setPersonalScope()
    const ensureLoaded = vi.fn()
    const ready = await run({ canViewBudget: ref(false), ensureLoaded })
    expect(ready.value).toBe(true)
    expect(ensureLoaded).not.toHaveBeenCalled()
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('SBG-006: hasBudgetViewPermission / canViewBudgetWith の三様', () => {
    // 権限あり（ADMIN は BUDGET_ADMIN と BUDGET_VIEW の両方を持つ。MEMBER は BUDGET_VIEW のみ）
    expect(hasBudgetViewPermission('org-a', [BUDGET_VIEW_PERMISSION])).toBe(true)
    // 権限なし（BUDGET_ADMIN だけでは BE の閲覧判定を満たさない前提で、BUDGET_VIEW 以外は不可）
    expect(hasBudgetViewPermission('org-a', [BUDGET_ADMIN_PERMISSION, 'SHIFT_VIEW'])).toBe(false)
    // 他テナント（slug 未解決）
    expect(hasBudgetViewPermission(null, [BUDGET_VIEW_PERMISSION])).toBe(false)
    // 保持中の権限が別組織のもの
    expect(
      canViewBudgetWith('org-b', { slug: 'org-a', permissions: [BUDGET_VIEW_PERMISSION] }),
    ).toBe(false)
    expect(
      canViewBudgetWith('org-a', { slug: 'org-a', permissions: [BUDGET_VIEW_PERMISSION] }),
    ).toBe(true)
    expect(canViewBudgetWith('org-a', null)).toBe(false)
  })
})
