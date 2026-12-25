<script setup lang="ts">
/**
 * チーム詳細「サポーター管理」タブ（永続シェル配下の子ルート・ADMIN・DEPUTY_ADMIN のみ。サポーター受け入れの ON/OFF は問わない）。
 * ヘッダ・タブは親 `pages/teams/[slug].vue`（ScopePageShell）が常駐描画する。
 * 直リンク防御として、権限/機能フラグ確定後に条件を満たさなければダッシュボードへ戻す。
 */
import { useTeamShellContext } from '~/composables/useTeamShellContext'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))

const { canManageScope, roleName, team } = useTeamShellContext()

// CMP-261010-1127 C1'': supporterEnabled は条件にしない。設定権限（ADMIN/DEPUTY_ADMIN。SYSTEM_ADMIN 単独は不可）のとき。
const canView = computed(() => canManageScope.value)

// CMP-261010-1128: 限定公開では申請が自動承認されない旨をパネルに出す
const restrictedVisibility = computed(() => {
  const visibility = team.value?.visibility?.visibility
  return visibility === 'GUESTS_AND_ABOVE' || visibility === 'SUPPORTERS_AND_ABOVE'
})

// 直リンク防御: チーム/権限が確定した時点で条件を満たさなければ戻す。
watch(
  [roleName, canManageScope],
  () => {
    if (team.value && roleName.value && !canView.value) {
      navigateTo(`/teams/${teamSlug.value}`)
    }
  },
  { immediate: true },
)
</script>

<template>
  <div class="mt-4">
    <SupporterManagementPanel
      v-if="canView"
      scope-type="team"
      scope-not-found-on-denied
      :scope-id="teamSlug"
      :restricted-visibility="restrictedVisibility"
    />
  </div>
</template>
