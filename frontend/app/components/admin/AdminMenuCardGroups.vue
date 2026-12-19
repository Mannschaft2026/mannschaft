<script setup lang="ts">
import {
  SCOPE_ADMIN_MENU_GROUPS,
  type ScopeAdminMenuGroup,
  type ScopeAdminMenuKey,
} from '~/composables/useScopeAdminMenuItems'

/**
 * 管理メニューのグループ別カード表示（CMP-260902-1016）。表示専用で API を呼ばない。
 * 項目 0 件のグループは見出しごと描画しない。全体 0 件は空状態（エラー表示ではない）。
 */
export interface AdminMenuCardItem {
  key: ScopeAdminMenuKey | 'no-shows' | 'penalty-settings'
  labelKey: string
  icon: string
  group: ScopeAdminMenuGroup
  /** リンク先（resolveScopeAdminMenuLink の結果） */
  to: string
  /** 「閲覧のみ」注記を出す */
  readOnly?: boolean
}

const props = defineProps<{
  items: readonly AdminMenuCardItem[]
}>()

const { t } = useI18n()

const sections = computed(() =>
  SCOPE_ADMIN_MENU_GROUPS
    .map(group => ({ group, items: props.items.filter(item => item.group === group) }))
    .filter(section => section.items.length > 0),
)
</script>

<template>
  <DashboardEmptyState
    v-if="sections.length === 0"
    data-testid="admin-menu-empty"
    icon="pi pi-inbox"
    :message="t('adminConsole.settingsHub.empty')"
  />
  <div v-else class="space-y-6">
    <section
      v-for="section in sections"
      :key="section.group"
      :data-admin-menu-group="section.group"
      class="space-y-3"
    >
      <h2 class="text-sm font-semibold text-surface-600 dark:text-surface-300">
        {{ t(`adminConsole.settingsHub.groups.${section.group}`) }}
      </h2>
      <div class="grid gap-4 sm:grid-cols-2">
        <SectionCard v-for="item in section.items" :key="item.key">
          <NuxtLink
            :to="item.to"
            :data-admin-menu-item="item.key"
            class="flex min-h-11 min-w-0 items-center justify-between gap-3 text-primary-600 hover:underline dark:text-primary-400"
          >
            <span class="flex min-w-0 items-center gap-2">
              <i :class="item.icon" aria-hidden="true" />
              <span>{{ t(item.labelKey) }}</span>
            </span>
            <i class="pi pi-arrow-right shrink-0" aria-hidden="true" />
          </NuxtLink>
          <p v-if="item.readOnly" class="mt-2 text-sm text-surface-500">
            {{ t('adminConsole.settingsHub.readOnly') }}
          </p>
        </SectionCard>
      </div>
    </section>
  </div>
</template>
