<script setup lang="ts">
import { getLoadErrorHttpStatus } from '~/utils/loadError'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  slug: string
}>()

const { t } = useI18n()
const slug = computed(() => props.slug)
const { roleName, isScopeAdmin: isAdmin, loadPermissions } = useRoleAccess(props.scopeType, slug)
const { getAdminActionRequired } = useScopeTabApi()
const { resolveScopeNumericId } = useScopeNumericId()
const flags = useFeatureFlagStore()
const { isRouteAvailable, filterAvailable } = useRouteAvailability()
const loading = ref(true)
const loadError = shallowRef<unknown>(null)
const confirmedScopeManager = ref(false)
// /scopes/{TYPE}/{id} の id には必ず数値 ID を渡す（slug を渡すと ScopeSlugIdConverter が TEAM として解決し別スコープを誤照会しうる）
const scopeNumericId = ref<string | null>(null)
// 無断欠席・ペナルティ区画だけの取得失敗（ハブ全体や既存リンクは巻き込まない）
const recruitmentLinkError = shallowRef<unknown>(null)
const recruitmentScopeType = computed(() => (props.scopeType === 'team' ? 'TEAM' : 'ORGANIZATION'))
const scopeManagerAccess = computed(
  () => isAdmin.value || roleName.value === 'DEPUTY_ADMIN' || confirmedScopeManager.value,
)
// 運営（SYSTEM_ADMIN）にはテナントの設定を出さない（戦役 Z-A PR3）。兼任のスコープ管理者だけが対象。
const hubAccess = computed(() => scopeManagerAccess.value)
const base = computed(
  () => `/${props.scopeType === 'team' ? 'teams' : 'organizations'}/${props.slug}`,
)

interface SettingsLink {
  /** `${base}/settings/` 配下の相対パス（absolutePath と排他） */
  path?: string
  /** スコープ設定配下ではない絶対パス（機能別キー・閉鎖先の判定は共通部品。BE 側 checkAdminOrAbove が権限の最終防衛） */
  absolutePath?: string
  title: string
  adminOnly?: boolean
  readOnly?: boolean
}

const links = computed(() => {
  const settings: SettingsLink[] = [
    { path: 'faq-settings', title: 'faq.settings.title', adminOnly: true },
    { path: 'public-settings', title: 'public.publicSettings.title' },
    {
      path: 'todo-status-labels',
      title: 'todo.statusLabel.management.title',
      adminOnly: props.scopeType === 'organization',
      readOnly: props.scopeType === 'team' && !isAdmin.value,
    },
  ]
  if (props.scopeType === 'team') {
    settings.unshift({ path: 'shift', title: 'teamShiftSettings.title' })
  } else {
    settings.push({
      path: 'notification-credits',
      title: 'notificationCredit.title',
      adminOnly: true,
    })
  }
  // 無断欠席・ペナルティ管理は BE の checkAdminOrAbove（ADMIN/DEPUTY_ADMIN）に合わせ、システム管理者の例外では出さない
  const recruitmentLinks: SettingsLink[] =
    scopeManagerAccess.value && scopeNumericId.value
      ? [
          {
            absolutePath: `/scopes/${recruitmentScopeType.value}/${scopeNumericId.value}/no-shows`,
            title: 'recruitment.noShow.adminPageTitle',
          },
          {
            absolutePath: `/scopes/${recruitmentScopeType.value}/${scopeNumericId.value}/penalty-settings`,
            title: 'recruitment.penalty.pageTitle',
          },
        ]
      : []
  const visibleSettings = settings.filter((link) => {
    if (!scopeManagerAccess.value) return false
    return !(link.adminOnly && !isAdmin.value)
  })
  // 機能別キー（募集。GATE_ROUTE_MAP に登録済み）・閉鎖先の判定は、どちらも共通部品（filterAvailable）に任せる。
  // 公開フラグ未取得の間は募集の導線を出さない
  return [
    ...filterAvailable(visibleSettings, (link) => `${base.value}/settings/${link.path ?? ''}`),
    ...(flags.publicLoaded
      ? filterAvailable(recruitmentLinks, (link) => link.absolutePath ?? '')
      : []),
  ]
})

/** 募集機能が有効なときだけ numericId を取得し、失敗はこの区画のエラーに留める */
async function loadRecruitmentLinks(requestedSlug: string, isCurrent: () => boolean) {
  recruitmentLinkError.value = null
  scopeNumericId.value = null
  // 募集機能が OFF（または閉鎖中）なら numericId の取得自体を省く。判定は共通部品（slug 部分はワイルドカード照合）
  if (
    !scopeManagerAccess.value ||
    !flags.publicLoaded ||
    !isRouteAvailable(`/scopes/${recruitmentScopeType.value}/${requestedSlug}/no-shows`)
  ) {
    return
  }
  try {
    const numericId = await resolveScopeNumericId(recruitmentScopeType.value, requestedSlug)
    if (isCurrent()) scopeNumericId.value = String(numericId)
  } catch (error) {
    if (isCurrent()) recruitmentLinkError.value = error
  }
}

let loadSequence = 0
async function loadPage() {
  const sequence = ++loadSequence
  const requestedSlug = props.slug
  const isCurrent = () => sequence === loadSequence && requestedSlug === props.slug
  loading.value = true
  loadError.value = null
  confirmedScopeManager.value = false
  scopeNumericId.value = null
  recruitmentLinkError.value = null
  try {
    const result = await loadPermissions()
    if (!isCurrent()) return
    if (!result.ok) throw result.error
    if (roleName.value === 'SYSTEM_ADMIN' && !isAdmin.value) {
      // 表示用ロールから兼任DEPUTYを推測せず、既存API入口の正準スコープ認可で確認する。
      try {
        await getAdminActionRequired(
          props.scopeType === 'team' ? 'TEAM' : 'ORGANIZATION',
          requestedSlug,
          0,
        )
        if (!isCurrent()) return
        confirmedScopeManager.value = true
      } catch (error) {
        if (!isCurrent()) return
        if (getLoadErrorHttpStatus(error) !== 403) throw error
      }
    }
    if (scopeManagerAccess.value && !flags.publicLoaded) {
      await flags.loadPublicFlags()
    }
    await loadRecruitmentLinks(requestedSlug, isCurrent)
  } catch (error) {
    if (isCurrent()) loadError.value = error
  } finally {
    if (isCurrent()) loading.value = false
  }
}

onMounted(loadPage)
watch(slug, loadPage)
</script>

<template>
  <div class="space-y-6 p-4 md:p-6">
    <PageHeader :title="t('adminConsole.cards.settings.title')" />
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="loadPage" />
    <DashboardEmptyState
      v-else-if="!hubAccess"
      icon="pi pi-lock"
      :message="t('adminConsole.middleware.accessDeniedBody')"
    />
    <div v-else class="grid gap-4 sm:grid-cols-2">
      <SectionCard v-for="link in links" :key="link.absolutePath ?? link.path">
        <NuxtLink
          :to="link.absolutePath ?? `${base}/settings/${link.path}`"
          class="flex min-h-11 min-w-0 items-center justify-between gap-3 text-primary-600 hover:underline dark:text-primary-400"
        >
          <span>{{ t(link.title) }}</span>
          <i class="pi pi-arrow-right shrink-0" aria-hidden="true" />
        </NuxtLink>
        <p v-if="link.readOnly" class="mt-2 text-sm text-surface-500">
          {{ t('adminConsole.settingsHub.readOnly') }}
        </p>
      </SectionCard>
      <SectionCard v-if="recruitmentLinkError">
        <DashboardErrorState :error="recruitmentLinkError" @retry="loadPage" />
      </SectionCard>
    </div>
  </div>
</template>
