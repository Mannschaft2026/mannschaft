<script setup lang="ts">
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'

/**
 * error.vue — Nuxt のエラーページ（404 / 500 等）。表示言語に追従する（CMP-261007-2053）。
 *
 * - ログイン画面風の中央カード（auth レイアウト）。認証ストアには触れない
 *   （認証初期化前・失敗時にも描画できなければならないため）。
 * - statusCode 404 は not_found_*、それ以外は generic_*（完全メンテナンス中は停止中の文言）。
 * - statusCode 以外の情報（message / statusMessage / stack / data）は一切描画しない。
 *   他テナント資源の 404 と不存在 URL の 404 を画面から区別できなくするため（情報漏洩防止）。
 * - 例外は先行リリースの範囲外ルートの閉鎖（A4-1。CMP-261201-2347）だけ: `data.reason === 'FEATURE_DISABLED'`
 *   のときは閉鎖文言（loadErrorState.states.featureDisabled）で描く。分岐に使うのは reason だけで、
 *   reason そのものも含め data の中身は描画しない。閉鎖はパスだけで決まるので、slug の実在・権限で表示は変わらない。
 * - i18n の初期化に失敗していても、固定のフォールバック文言と復帰操作を出す（生のキーは出さない）。
 */
interface ErrorPageProps {
  error: {
    statusCode?: number
    statusMessage?: string
    message?: string
    stack?: string
    data?: unknown
    url?: string
  }
}

const props = defineProps<ErrorPageProps>()

type Translate = (key: string) => string

let translate: Translate | undefined
let localeRef: { value?: string } | undefined
try {
  const i18n = useI18n()
  translate = typeof i18n.t === 'function' ? (i18n.t as Translate) : undefined
  localeRef = i18n.locale as { value?: string } | undefined
} catch {
  // i18n が初期化できていない場合はフォールバック文言で描画する（握りつぶしではなく縮退表示）
  translate = undefined
}

// i18n 失敗時だけ使う固定の縮退文言（通常経路では error_page.* と loadErrorState.states.featureDisabled.* を引く）。
// UI 文字列の直書き禁止（i18n ルール）の例外: i18n の初期化に失敗してもエラーページは描けなければならないため、
// 既定ロケール ja の文言を最後の砦として持つ（CMP-261007-2053 の既存作法。閉鎖の 2 行も同じ扱い）。
const FALLBACK = {
  not_found_title: 'ページが見つかりません',
  not_found_description: 'お探しのページは存在しないか、移動または削除された可能性があります。',
  generic_title: 'エラーが発生しました',
  generic_description: 'しばらくしてからもう一度お試しください。',
  back_home: 'ホームへ戻る',
  feature_disabled_title: '現在この機能は提供していません',
  feature_disabled_description:
    'この機能は現在提供しておりません。提供を開始するまでお待ちください。',
  maintenance_title: 'メンテナンス中です',
  maintenance_description: '運営の操作を除き、現在サービスを利用できません。',
} as const

type FallbackKey = keyof typeof FALLBACK

// 通常経路で引く i18n キー。閉鎖文言は既存の loadErrorState.states.featureDisabled を流用する。
const KEYS: Record<FallbackKey, string> = {
  not_found_title: 'error_page.not_found_title',
  not_found_description: 'error_page.not_found_description',
  generic_title: 'error_page.generic_title',
  generic_description: 'error_page.generic_description',
  back_home: 'error_page.back_home',
  feature_disabled_title: 'loadErrorState.states.featureDisabled.title',
  feature_disabled_description: 'loadErrorState.states.featureDisabled.message',
  maintenance_title: 'maintenance_mode.screen.title',
  maintenance_description: 'maintenance_mode.banner.stopped',
}

const text = (key: FallbackKey): string => {
  if (!translate) return FALLBACK[key]
  try {
    const fullKey = KEYS[key]
    const value = translate(fullKey)
    return value && value !== fullKey ? value : FALLBACK[key]
  } catch {
    return FALLBACK[key]
  }
}

/** 範囲外ルートの閉鎖か。data は reason の一致を見るだけで、中身を描画には使わない。 */
const isFeatureDisabled = computed(() => {
  const data = props.error?.data
  return (
    typeof data === 'object' &&
    data !== null &&
    (data as { reason?: unknown }).reason === 'FEATURE_DISABLED'
  )
})
const isNotFound = computed(() => props.error?.statusCode === 404)
// 案内（MaintenanceGate）で覆わない管理画面でも、開けなかったのが完全メンテナンスのためだと示す。
// バナーの部品は認証ストアに触れるため、このページには置かない
const { status: maintenanceStatus } = useMaintenanceStatus()
const isStopped = computed(() => !isNotFound.value && maintenanceStatus.value?.mode === 'MAINTENANCE')
const title = computed(() => {
  if (isFeatureDisabled.value) return text('feature_disabled_title')
  if (isStopped.value) return text('maintenance_title')
  return text(isNotFound.value ? 'not_found_title' : 'generic_title')
})
const description = computed(() => {
  if (isFeatureDisabled.value) return text('feature_disabled_description')
  if (isStopped.value) return text('maintenance_description')
  return text(isNotFound.value ? 'not_found_description' : 'generic_description')
})
const backHome = computed(() => text('back_home'))

useHead(() => ({
  htmlAttrs: { lang: localeRef?.value || 'ja' },
}))

const router = useRouter()

/**
 * 「ホームへ戻る」。一般のエラーは clearError({ redirect: '/' })（CMP-261007-2053 の契約）。
 * 閉鎖表示だけは / へ force 付きで置き換えてからエラーを消す（A4-1 T5）: SPA 内遷移で閉鎖したとき、Nuxt は遷移を
 * 中断したままなのでルーターの現在地は遷移元（/ や /dashboard）のまま、URL だけが閉鎖ページを指す
 * （`~/utils/closedRouteUrl`）。clearError({ redirect: '/' }) の router.replace('/') は遷移元と同じ地点として
 * 何もせず、画面だけがホームに戻って URL が閉鎖ページに残る。force なら同じ地点でも遷移して URL を置き換え、
 * ログイン済みの / → /dashboard の誘導にも force が引き継がれる。順序は Nuxt の clearError（遷移してから消す）に合わせる。
 */
const goHome = async () => {
  if (!isFeatureDisabled.value) return clearError({ redirect: '/' })
  let failure: Awaited<ReturnType<typeof router.replace>>
  try {
    failure = await router.replace({ path: '/', force: true })
  } catch (error) {
    // 遷移の例外は握りつぶさない。閉鎖表示は残したまま Nuxt のエラー処理（app:error フック）へ渡す。
    showError(error as Error)
    return
  }
  // 遷移が中断・取り消し（NavigationFailure）になったら、ホームへ移っていないので閉鎖表示を消さない。
  if (failure) return
  await clearError()
}
</script>

<template>
  <!-- 完全メンテナンスの 503 でこのページになったときも案内を出す（app.vue はこのページに置き換わる） -->
  <MaintenanceGate error-page>
    <NuxtLayout name="auth">
      <div class="flex flex-col items-center gap-4 text-center" data-testid="error-page">
        <span v-if="isFeatureDisabled" class="hidden" data-testid="error-page-feature-disabled" />
        <h2 class="text-xl font-bold" data-testid="error-page-title">{{ title }}</h2>
        <p
          class="text-sm text-surface-600 dark:text-surface-300"
          data-testid="error-page-description"
        >
          {{ description }}
        </p>
        <Button :label="backHome" data-testid="error-page-home" @click="goHome" />
      </div>
    </NuxtLayout>
  </MaintenanceGate>
</template>
