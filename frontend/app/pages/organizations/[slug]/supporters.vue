<script setup lang="ts">
/**
 * 組織詳細「サポーター管理」タブ（永続シェル配下の子ルート・ADMIN・DEPUTY_ADMIN のみ。サポーター受け入れの ON/OFF は問わない）。
 * ヘッダ・タブは親 `pages/organizations/[slug].vue`（ScopePageShell）が常駐描画する。
 * 直リンク防御として、条件確定後に条件を満たさなければダッシュボードへ戻す。
 */
import { useOrgShellContext } from '~/composables/useOrgShellContext'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))

const { canManageScope, roleName, org } = useOrgShellContext()

// CMP-261010-1127 C1'': supporterEnabled は条件にしない。設定権限（ADMIN/DEPUTY_ADMIN。SYSTEM_ADMIN 単独は不可）のとき。
const canView = computed(() => canManageScope.value)

watch(
  [roleName, canManageScope],
  () => {
    if (org.value && roleName.value && !canView.value) {
      navigateTo(`/organizations/${orgSlug.value}`)
    }
  },
  { immediate: true },
)
</script>

<template>
  <div class="mt-4">
    <SupporterManagementPanel
      v-if="canView"
      scope-type="organization"
      :scope-id="orgSlug"
      scope-not-found-on-denied
    />
  </div>
</template>
