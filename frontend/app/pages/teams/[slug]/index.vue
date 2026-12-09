<script setup lang="ts">
/**
 * チーム詳細「ダッシュボード」タブ（永続シェル配下の子ルート）。
 *
 * ヘッダ・タブ・サイドバーは親 `pages/teams/[slug].vue`（ScopePageShell）が常駐描画する。
 * 本ページは ScopeDashboard 本体のみを描画し、権限・可視性はシェルコンテキストから inject する。
 */
import { useTeamShellContext } from '~/composables/useTeamShellContext'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const route = useRoute()
const auth = useAuthStore()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)
const { t } = useI18n()
const flags = useFeatureFlagStore()
const familyCareEnabled = computed(
  () => flags.publicLoaded && flags.isEnabled('FEATURE_FAMILY_CARE_ENABLED'),
)
const {
  ready: attendancePermissionsReady,
  canRecordDaily,
  canRecordPeriod,
  loadPermissions: loadAttendancePermissions,
} = useAttendancePermissions(teamSlug)
const showSchoolAttendance = computed(
  () => familyCareEnabled.value && attendancePermissionsReady.value
    && (canRecordDaily.value || canRecordPeriod.value),
)

const {
  team,
  displayName,
  effectiveViewerRole,
  adminLens,
  isAdminOrDeputy,
  widgetVisibilitySettings,
} = useTeamShellContext()

// F09.19.10: Spotlight 掲載面用の数値スコープ ID。team.id は URL 識別子（slug）で数値化できないため
// （旧実装は team.id を誤って数値扱いしていた）、BE が内部連携専用に公開する numericId を文字列化して渡す。
const teamScopeNumericId = computed(() =>
  team.value?.numericId != null ? String(team.value.numericId) : undefined,
)

watch([teamSlug, () => auth.user?.id, familyCareEnabled, gateState], ([, , enabled, gate]) => {
  if (enabled && gate === 'ok') void loadAttendancePermissions()
}, { immediate: true })
</script>

<template>
  <div>
    <ScopeNotFound v-if="gateState === 'notFound'" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div class="mt-4">
    <section v-if="showSchoolAttendance" class="mb-4 rounded-lg border border-surface-200 bg-surface-0 p-4 dark:border-surface-700 dark:bg-surface-900" data-testid="school-attendance-links">
      <h2 class="text-base font-semibold text-surface-800 dark:text-surface-100">
        {{ t('school.attendance.navigation.title') }}
      </h2>
      <div class="mt-3 flex flex-wrap gap-3">
        <NuxtLink v-if="canRecordDaily" :to="`/teams/${teamSlug}/school-attendance/daily-roll-call`" class="text-primary hover:underline" data-testid="school-attendance-daily-roll-call-link">
          {{ t('school.attendance.navigation.dailyRollCall') }}
        </NuxtLink>
        <NuxtLink v-if="canRecordPeriod" :to="`/teams/${teamSlug}/school-attendance/period-attendance`" class="text-primary hover:underline" data-testid="school-attendance-period-attendance-link">
          {{ t('school.attendance.navigation.periodAttendance') }}
        </NuxtLink>
      </div>
    </section>
    <ScopeDashboard
      :key="[teamSlug, auth.user?.id].join(':')"
      scope-type="team"
      :scope-id="teamSlug"
      :scope-numeric-id="teamScopeNumericId"
      :scope-name="displayName"
      :scope-template="team?.location?.template"
      :viewer-role="effectiveViewerRole"
      :is-admin-or-deputy="adminLens && isAdminOrDeputy"
      :visibility-map="widgetVisibilitySettings"
    />
  </div>
    </template>
  </div>
</template>
