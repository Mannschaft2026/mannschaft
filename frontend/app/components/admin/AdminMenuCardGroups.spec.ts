/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）AC-9: 管理メニューのグループ別カード表示。
 *
 * ## 実装側が満たすべきインターフェース（このテストが正本）
 *
 * ファイル: `frontend/app/components/admin/AdminMenuCardGroups.vue`（表示専用。API を呼ばない）
 *
 * ```ts
 * export interface AdminMenuCardItem {
 *   key: ScopeAdminMenuKey
 *   labelKey: string
 *   icon: string
 *   group: ScopeAdminMenuGroup
 *   to: string            // リンク先（resolveScopeAdminMenuLink の結果）
 *   readOnly?: boolean    // 「閲覧のみ」注記（adminConsole.settingsHub.readOnly）を出す
 * }
 * defineProps<{ items: readonly AdminMenuCardItem[] }>()
 * ```
 *
 * DOM の約束:
 * - グループごとに `[data-admin-menu-group="<group>"]` の区画。見出しは `adminConsole.settingsHub.groups.<group>`。
 *   区画の並びは SCOPE_ADMIN_MENU_GROUPS の順。項目 0 件のグループは見出しごと描画しない。
 * - 各項目は `a[data-admin-menu-item="<key>"]`（href = to）。
 * - 全体 0 件は `[data-testid="admin-menu-empty"]` に `adminConsole.settingsHub.empty`（エラー表示ではない）。
 */
import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import AdminMenuCardGroups from './AdminMenuCardGroups.vue'

function t(key: string): string {
  return useNuxtApp().$i18n.t(key)
}

describe('AdminMenuCardGroups', () => {
  it('AC-9: 0件なら空状態メッセージを出し、エラー表示・リンク・グループ見出しを出さない', async () => {
    const wrapper = await mountSuspended(AdminMenuCardGroups, { props: { items: [] } })
    const empty = wrapper.find('[data-testid="admin-menu-empty"]')
    expect(empty.exists()).toBe(true)
    expect(empty.text()).toContain(t('adminConsole.settingsHub.empty'))
    expect(t('adminConsole.settingsHub.empty')).not.toBe('adminConsole.settingsHub.empty')
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(false)
    expect(wrapper.findAll('a')).toHaveLength(0)
    expect(wrapper.findAll('[data-admin-menu-group]')).toHaveLength(0)
  })

  it('AC-9: 1件のみなら、その1件と所属グループだけを出す（空グループは見出しごと非表示）', async () => {
    const wrapper = await mountSuspended(AdminMenuCardGroups, {
      props: {
        items: [{ key: 'vendors', labelKey: 'teamSidebar.item.vendors', icon: 'pi pi-briefcase', group: 'facility', to: '/admin/vendors?scope=teams&scopeId=42' }],
      },
    })
    expect(wrapper.find('[data-testid="admin-menu-empty"]').exists()).toBe(false)
    const groups = wrapper.findAll('[data-admin-menu-group]')
    expect(groups.map(g => g.attributes('data-admin-menu-group'))).toEqual(['facility'])
    expect(groups[0]!.text()).toContain(t('adminConsole.settingsHub.groups.facility'))
    const links = wrapper.findAll('a[data-admin-menu-item]')
    expect(links).toHaveLength(1)
    expect(links[0]!.attributes('href')).toBe('/admin/vendors?scope=teams&scopeId=42')
    expect(links[0]!.text()).toContain(t('teamSidebar.item.vendors'))
  })

  it('AC-1/AC-9: 複数グループは定義順に並び、各項目は自分のグループ区画の中に出る。readOnly は注記を出す', async () => {
    const wrapper = await mountSuspended(AdminMenuCardGroups, {
      props: {
        items: [
          { key: 'vendors', labelKey: 'teamSidebar.item.vendors', icon: 'pi pi-briefcase', group: 'facility', to: '/admin/vendors?scope=teams&scopeId=42' },
          { key: 'todo-status-labels', labelKey: 'todo.statusLabel.management.title', icon: 'pi pi-list', group: 'operations', to: '/teams/sample/settings/todo-status-labels', readOnly: true },
          { key: 'line-settings', labelKey: 'teamSidebar.item.lineSettings', icon: 'pi pi-comment', group: 'communication', to: '/admin/line-settings' },
        ],
      },
    })
    expect(wrapper.findAll('[data-admin-menu-group]').map(g => g.attributes('data-admin-menu-group')))
      .toEqual(['operations', 'communication', 'facility'])
    expect(wrapper.find('[data-admin-menu-group="communication"] a[data-admin-menu-item="line-settings"]').attributes('href'))
      .toBe('/admin/line-settings')
    const todo = wrapper.find('[data-admin-menu-group="operations"]')
    expect(todo.find('a[data-admin-menu-item="todo-status-labels"]').exists()).toBe(true)
    expect(todo.text()).toContain(t('adminConsole.settingsHub.readOnly'))
    expect(wrapper.find('[data-admin-menu-group="facility"]').text()).not.toContain(t('adminConsole.settingsHub.readOnly'))
  })
})
