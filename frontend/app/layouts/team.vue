<script setup lang="ts">
import { SCOPE_FRAME_ROLE_RELOAD } from '~/composables/scopeFrameRole'

const route = useRoute()
const showSidebar = ref(false)

// teamId（slug）を route params から取得
// [slug] ルート配下では params.id は undefined になるため params.slug を読む
const teamId = computed(() => {
  const slug = route.params.slug
  return slug ? String(Array.isArray(slug) ? slug[0] : slug) : null
})

const scopeId = computed(() => teamId.value ?? '')
const schoolTeam = provideSchoolTeamContext(scopeId)
onMounted(schoolTeam.load)
watch(scopeId, schoolTeam.load)
const { roleName, roleLoadFailed, roleLoadError, loadPermissions } = useRoleAccess('team', scopeId)
provide(SCOPE_FRAME_ROLE_RELOAD, loadPermissions)
// 学校チームの判定（チーム詳細の取得）はサポーターのメニューに関係しないので、読み込み中・取得失敗を出さない（CMP-261226-0029）。
const isSupporter = computed(() => roleName.value === 'SUPPORTER')
const canShowSidebar = computed(() => canOpenScopeSidebar(roleName.value))

onMounted(() => {
  void loadPermissions()
})

// ルート変更時にDrawerを閉じる
watch(() => route.path, () => {
  showSidebar.value = false
})

// サイドバー化 Phase2 AC-14: チーム画面滞在中のグローバルサイドバー自動レール収縮は
// AppShell 内の useScopeAutoRail()（「現在ルートがスコープ配下か」の単一判定源）が担う。
// 本レイアウトでの onMounted/onUnmounted 結線は行わない — 永続シェル
// （pages/teams/[slug].vue・ScopePageShell）とのレイアウト切替時に unmount の
// setForceRail(false) が正しい状態を上書きする順序競合を生むため。
//
// サイドバー撤去: デスクトップ固定 <aside> を廃止し、全画面サイズでハンバーガー→Drawer
// 方式に統一（ScopePageShell と同一パターン）。SPA 遷移感の改善と画面スペース確保のため。
</script>

<template>
  <NuxtLayout name="default">
    <div class="flex" style="min-height: calc(100vh - var(--app-header-h))">
      <!-- 全画面用 Drawer サイドバー（固定 <aside> 撤去・ScopePageShell と同一パターン） -->
      <Drawer v-if="canShowSidebar" v-model:visible="showSidebar" position="left" class="!w-72">
        <template #header>
          <span class="font-semibold">{{ $t('common.menu') }}</span>
        </template>
        <DashboardErrorState v-if="!isSupporter && schoolTeam.error.value" :error="schoolTeam.error.value" @retry="schoolTeam.load" />
        <PageLoading v-else-if="!isSupporter && schoolTeam.loading.value" />
        <TeamSidebar v-if="teamId" :team-id="teamId" :role-name="roleName" :team-template="schoolTeam.template.value" :team-numeric-id="schoolTeam.teamId.value" />
      </Drawer>

      <!-- メインコンテンツ -->
      <div class="flex-1 min-w-0">
        <!-- サイドバー開閉ボタン（全画面サイズで表示） -->
        <div v-if="canShowSidebar" class="px-4 pt-3">
          <Button
            icon="pi pi-bars"
            class="min-h-11 min-w-11"
            text
            size="small"
            :aria-label="$t('common.openNavigation')"
            data-testid="scope-sidebar-toggle"
            @click="showSidebar = true"
          />
        </div>
        <ScopeMenuLoadError :failed="roleLoadFailed" :error="roleLoadError" @retry="loadPermissions" />
        <slot />
      </div>
    </div>
  </NuxtLayout>
</template>
