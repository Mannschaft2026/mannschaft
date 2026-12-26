<script setup lang="ts">
/**
 * F04.9 §CMP-260909-1141: チーム確認通知設定ページ。
 *
 * 従来は /admin/reservation-settings.vue（予約ライン CRUD と無関係に同居し、
 * サイドバーからリンクの無い到達不能ページ）が確認通知3コンポーネントの唯一の描画元だった。
 * 各コンポーネントは既にスコープ汎用（scopeType/scopeId を props で受け取るだけで
 * useScopeStore を直接読まない）ため、設定/配下へそのまま移設する。
 *
 * scopeId はチームシェルが解決した数値IDを使う。グローバルスコープストアは
 * この設定ページへ遷移した時点で未確定の場合があるため、依存しない。
 */
definePageMeta({ layout: 'team', middleware: ['auth', 'confirmable-notification-guard'] })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, team: gateTeam, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const scopeId = ref('')
const scopeLoading = ref(true)
const groupsVersion = ref(0)
const templatesVersion = ref(0)
const circulationPath = computed(() => `/teams/${String(route.params.slug)}/circulation`)

const historyRef = ref<{ refresh: () => void } | null>(null)
function onNotificationSent() {
  historyRef.value?.refresh()
}

onGateOk(async () => {
  try {
    // 可否判定（useTeamAccessGate）が取得済みのチーム詳細から数値 ID を得る。ここで再取得しない。
    const numericId = Number(gateTeam.value?.numericId)
    if (!Number.isSafeInteger(numericId) || numericId <= 0) throw new Error('team_numeric_id_missing')
    scopeId.value = String(numericId)
  }
  catch {
    showError(createError({ statusCode: 503, statusMessage: 'Service Unavailable', fatal: true }))
  }
  finally {
    scopeLoading.value = false
  }
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-4xl p-4">
        <PageHeader :title="$t('confirmable.page.settings_title')" />
        <p class="-mt-3 mb-5 text-sm text-surface-500">
          {{ $t('confirmable.page.settings_subtitle') }}
        </p>
        <ConfirmableCirculationGuide current-feature="quickConfirm" :target-path="circulationPath" />

        <PageLoading v-if="scopeLoading" />
        <template v-else-if="scopeId">
          <!-- 日常操作を先に、低頻度の設定を最後に表示する。 -->
          <section class="mt-8">
            <h2 class="mb-4 text-lg font-semibold">{{ $t('confirmable.send') }}</h2>
            <ConfirmableNotificationSender
              scope-type="TEAM"
              :scope-id="scopeId"
              :groups-version="groupsVersion + templatesVersion"
              @sent="onNotificationSent"
            />
          </section>

          <section class="mt-8">
            <h2 class="mb-4 text-lg font-semibold">{{ $t('confirmable.history') }}</h2>
            <ConfirmableNotificationHistory
              ref="historyRef"
              scope-type="TEAM"
              :scope-id="scopeId"
            />
          </section>

          <section class="mt-8">
            <h2 class="mb-4 text-lg font-semibold">{{ $t('confirmable.recipient_groups') }}</h2>
            <ConfirmableRecipientGroupManager scope-type="TEAM" :scope-id="scopeId" @changed="groupsVersion++" />
          </section>

          <section class="mt-8">
            <ConfirmableTemplateManager scope-type="TEAM" :scope-id="scopeId" :groups-version="groupsVersion" @changed="templatesVersion++" />
          </section>

          <section class="mt-8">
            <h2 class="mb-4 text-lg font-semibold">{{ $t('confirmable.settings') }}</h2>
            <ConfirmableNotificationSettings scope-type="TEAM" :scope-id="scopeId" />
          </section>
        </template>
      </div>
    </template>
  </div>
</template>
