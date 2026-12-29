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
// 学校の出欠（範囲外）は、閉鎖中・閉鎖状態が未取得のときは導線を出さず、権限 API も呼ばない（先行リリース A4-2）
const extendedScopeOpen = useExtendedScopeOpen()
const showSchoolAttendance = computed(
  () => extendedScopeOpen.value && familyCareEnabled.value && attendancePermissionsReady.value
    && (canRecordDaily.value || canRecordPeriod.value),
)

const {
  team,
  displayName,
  roleName,
  effectiveViewerRole,
  roleName: shiftRoleName,
  roleResolved,
  roleLoadFailed,
  permissionsLoading,
  adminLens,
  isAdminOrDeputy,
  widgetVisibilitySettings,
} = useTeamShellContext()

const canViewBilling = computed(() =>
  roleResolved.value && !roleLoadFailed.value
  && ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(effectiveViewerRole.value),
)

const announcementRole = computed(() => {
  if (gateState.value !== 'ok' || !roleResolved.value || roleLoadFailed.value) return null
  const role = roleName.value
  return role === 'ADMIN' || role === 'DEPUTY_ADMIN' || role === 'MEMBER' ? role : null
})
const featureVisibility = useScopeFeatureVisibility('team', teamSlug, announcementRole, () => !adminLens.value)
const canViewAnnouncements = computed(() =>
  announcementRole.value !== null && featureVisibility.isVisible('announcements'),
)

// F09.19.10: Spotlight 掲載面用の数値スコープ ID。team.id は URL 識別子（slug）で数値化できないため
// （旧実装は team.id を誤って数値扱いしていた）、BE が内部連携専用に公開する numericId を文字列化して渡す。
const teamScopeNumericId = computed(() =>
  team.value?.numericId != null ? String(team.value.numericId) : undefined,
)

watch([teamSlug, () => auth.user?.id, familyCareEnabled, gateState, extendedScopeOpen], ([, , enabled, gate, open]) => {
  if (open && enabled && gate === 'ok') void loadAttendancePermissions()
}, { immediate: true })
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div class="mt-4">
    <GuardedLink
      v-if="canViewAnnouncements"
      :to="`/teams/${teamSlug}/announcements`"
      class="mb-3 mr-4 inline-flex min-h-11 items-center gap-2 text-sm text-primary hover:underline"
      data-testid="team-dashboard-announcements-link"
    >
      <i class="pi pi-megaphone" aria-hidden="true" />
      {{ t('teamSidebar.item.announcements') }}
    </GuardedLink>
    <GuardedLink
      v-if="canViewBilling"
      :to="`/teams/${teamSlug}/settings/billing`"
      class="mb-3 inline-flex min-h-11 items-center gap-2 text-sm text-primary hover:underline"
      data-testid="team-dashboard-billing-link"
    >
      <i class="pi pi-credit-card" aria-hidden="true" />
      {{ t('teamSidebar.item.billing') }}
    </GuardedLink>
    <section v-if="showSchoolAttendance" class="mb-4 rounded-lg border border-surface-200 bg-surface-0 p-4 dark:border-surface-700 dark:bg-surface-900" data-testid="school-attendance-links">
      <h2 class="text-base font-semibold text-surface-800 dark:text-surface-100">
        {{ t('school.attendance.navigation.title') }}
      </h2>
      <div class="mt-3 flex flex-wrap gap-3">
        <GuardedLink v-if="canRecordDaily" :to="`/teams/${teamSlug}/school-attendance/daily-roll-call`" class="text-primary hover:underline" data-testid="school-attendance-daily-roll-call-link">
          {{ t('school.attendance.navigation.dailyRollCall') }}
        </GuardedLink>
        <GuardedLink v-if="canRecordPeriod" :to="`/teams/${teamSlug}/school-attendance/period-attendance`" class="text-primary hover:underline" data-testid="school-attendance-period-attendance-link">
          {{ t('school.attendance.navigation.periodAttendance') }}
        </GuardedLink>
      </div>
    </section>
    <ScopeDashboard
      :key="[teamSlug, auth.user?.id].join(':')"
      scope-type="team"
      :shift-access-resolved="roleResolved && !roleLoadFailed && !permissionsLoading && ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(shiftRoleName ?? '')"
      :scope-id="teamSlug"
      :scope-numeric-id="teamScopeNumericId"
      :scope-name="displayName"
      :scope-template="team?.location?.template"
      :viewer-role="effectiveViewerRole"
      :public-scope="team?.visibility?.visibility === 'PUBLIC' && roleResolved && !roleLoadFailed"
      :is-admin-or-deputy="adminLens && isAdminOrDeputy"
      :visibility-map="widgetVisibilitySettings"
    />
  </div>
    </template>
  </div>
</template>
