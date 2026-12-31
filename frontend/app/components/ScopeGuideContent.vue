<script setup lang="ts">
import type { ModuleCatalog, ModuleCatalogItem } from '~/composables/useAdminDashboardApi'
import { useExtendedScopeView, type ExtendedScopeView } from '~/composables/useExtendedScopeView'
import type { StorageScopeUsage } from '~/types/storage'
import { formatBytes } from '~/utils/formatBytes'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  slug: string
}>()

const { t } = useI18n()
const { moduleName, moduleDescription } = useModuleCatalogI18n()
const moduleApi = useAdminDashboardApi()
const storageApi = useStorageUsageApi()
const scopeOpen = useExtendedScopeOpen()
const { syncClosure } = useExtendedScopeView()

/** 範囲外の語を含む文言は、開放側の案内を出せないとき `_closed` を引く。 */
function closable(key: string): string {
  return guideOpen.value ? key : `${key}_closed`
}

/** チーム側だけに範囲外の語を含む、ロール別の文言キー。 */
const TEAM_CLOSABLE_KEYS: readonly string[] = ['intro', 'qa1Answer', 'qa3Answer']

function guideKey(key: string): string {
  const fullKey = `scopeGuide.${scopeKey.value}.${key}`
  return scopeKey.value === 'team' && TEAM_CLOSABLE_KEYS.includes(key) ? closable(fullKey) : fullKey
}

const catalog = ref<ModuleCatalog | null>(null)
/** 表示中のカタログの表示版（BE が範囲外を隠した時点の開閉）。 */
const catalogView = ref<ExtendedScopeView | null>(null)
const storage = ref<StorageScopeUsage | null>(null)
/** 表示中のカタログを取得した要求の番号。容量の取り直しの鍵に使う。 */
const catalogRequestId = ref(0)
const loading = ref(true)
const loadError = ref(false)
let loadRequestId = 0
/** 容量の取得の世代。閉鎖・取り直しより前の要求は、応答を反映しない。 */
let storageGeneration = 0

const scopeKey = computed(() => props.scopeType === 'team' ? 'team' : 'organization')
// 開放側の案内（有料の札・料金の Q&A・プランへの導線・範囲外の語）は、公開フラグとカタログの表示版の
// 両方が開放のときだけ出す。閉鎖・未取得・失敗・食い違い・再同期中は閉鎖側（fail-closed。陣 A4-7 T5）。
const guideOpen = computed(() => scopeOpen.value && catalogView.value === 'OPEN')
// 閉鎖側では、BE が範囲外を除いた応答（CLOSED）の項目だけを描く。
const featuresAvailable = computed(() => guideOpen.value || catalogView.value === 'CLOSED')
const modules = computed<ModuleCatalogItem[]>(() =>
  featuresAvailable.value ? catalog.value?.modules ?? [] : [],
)
// 容量（ストレージ）の問い・導線・Q&A は開放側の案内と同じ条件のときだけ出し、使用量 API もそのときだけ呼ぶ
// （閉鎖・未取得・失敗・食い違いでは出さず呼ばない。陣 A4-7 T15。マスター裁可 2026-12-30「どちらも閉鎖中は隠す」）。
const storageVisible = computed(() => guideOpen.value)
/** 組織の Q&A のうち容量に触れるもの（qa2「チームとストレージ容量は共通ですか？」）。 */
const ORGANIZATION_STORAGE_QA = 2
const qaIndexes = computed<number[]>(() =>
  [1, 2, 3].filter(index =>
    storageVisible.value || scopeKey.value !== 'organization' || index !== ORGANIZATION_STORAGE_QA),
)

function mismatchesClosure(view: ExtendedScopeView | null): boolean {
  return view !== null && (view === 'OPEN') !== scopeOpen.value
}

async function loadGuide(): Promise<void> {
  const requestId = ++loadRequestId
  const requestedScopeType = props.scopeType
  const requestedSlug = props.slug
  loading.value = true
  loadError.value = false
  catalog.value = null
  catalogView.value = null
  const startedOpen = scopeOpen.value

  try {
    // この API は対象スコープの MEMBER 以上だけが取得できる。直リンク時の閲覧ゲートも兼ねる。
    const result = await moduleApi.getModuleCatalogWithView(requestedScopeType, requestedSlug)
    if (requestId !== loadRequestId) return
    // 取得中に開閉が変わって応答が古くなっていたら、取り直す。
    if (startedOpen !== scopeOpen.value && mismatchesClosure(result.view)) {
      void loadGuide()
      return
    }
    catalog.value = result.data
    catalogView.value = result.view
    catalogRequestId.value = requestId
    loading.value = false
    // 公開フラグが食い違う（未取得を含む）なら取り直す。
    void syncClosure(result.view)
  }
  catch {
    if (requestId === loadRequestId) {
      loadError.value = true
      loading.value = false
    }
  }
}

async function loadStorage(): Promise<void> {
  const generation = ++storageGeneration
  const requestedScopeType = props.scopeType
  const requestedSlug = props.slug
  try {
    const usages = await storageApi.getMyStorageUsage()
    if (generation === storageGeneration) {
      storage.value = usages.find(usage =>
        usage.scopeType === (requestedScopeType === 'team' ? 'TEAM' : 'ORGANIZATION')
        && usage.slug === requestedSlug,
      ) ?? null
    }
  }
  catch {
    // 機能案内は表示し、容量は専用画面への導線で確認できるようにする。
  }
}

watch(() => [props.scopeType, props.slug] as const, loadGuide)
// 容量は、表示中のカタログが開放側の案内を出せるときだけ取る。閉鎖側になったら取得済みの値と応答待ちを捨てる。
watch(
  () => storageVisible.value && catalog.value ? catalogRequestId.value : null,
  (key) => {
    storageGeneration++
    storage.value = null
    if (key !== null) void loadStorage()
  },
)
// 開閉が変わり、表示中のカタログがその版でなくなったら取り直す。
watch(scopeOpen, () => {
  if (catalog.value && mismatchesClosure(catalogView.value)) void loadGuide()
})
onMounted(loadGuide)
</script>

<template>
  <div class="mt-4 space-y-4" data-testid="scope-guide">
    <PageHeader :title="t(`scopeGuide.${scopeKey}.title`)">
      <template #subtitle>
        <span class="text-sm text-surface-600 dark:text-surface-300">{{ t(guideKey('intro')) }}</span>
      </template>
    </PageHeader>

    <PageLoading v-if="loading" />
    <Message v-else-if="loadError" severity="error" :closable="false" data-testid="scope-guide-load-error">
      {{ t('scopeGuide.loadError') }}
    </Message>
    <template v-else-if="catalog">
      <SectionCard :title="t(`scopeGuide.${scopeKey}.featuresTitle`)">
        <p class="mb-4 text-sm text-surface-600 dark:text-surface-300">
          {{ t(`scopeGuide.${scopeKey}.featuresDescription`) }}
        </p>
        <div v-if="modules.length" class="grid gap-3 md:grid-cols-2">
          <div
            v-for="module in modules"
            :key="module.moduleId"
            class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
          >
            <div class="flex flex-wrap items-center gap-2">
              <h3 class="font-semibold">{{ moduleName(module) }}</h3>
              <Tag
                :severity="module.isEnabled ? 'success' : 'secondary'"
                :value="t(module.isEnabled ? 'scopeGuide.enabled' : 'scopeGuide.disabled')"
              />
              <Tag
                v-if="guideOpen && module.requiresPaidPlan"
                severity="warn"
                :value="t('scopeGuide.paidRequired')"
              />
              <Tag
                v-if="module.levelAvailable === false"
                severity="secondary"
                :value="t('scopeGuide.unavailable')"
              />
            </div>
            <p v-if="moduleDescription(module)" class="mt-2 text-sm text-surface-600 dark:text-surface-300">
              {{ moduleDescription(module) }}
            </p>
          </div>
        </div>
        <p
          v-else-if="!featuresAvailable"
          class="text-sm text-surface-600 dark:text-surface-300"
          data-testid="scope-guide-features-unavailable"
        >
          {{ t('scopeGuide.featuresUnavailable') }}
        </p>
        <p v-else class="text-sm text-surface-600 dark:text-surface-300">
          {{ t('scopeGuide.noOptionalModules') }}
        </p>
      </SectionCard>

      <SectionCard :title="t(closable('scopeGuide.limitsTitle'))">
        <dl class="space-y-3 text-sm">
          <div>
            <dt class="font-semibold">{{ t(closable('scopeGuide.optionalLimitQuestion')) }}</dt>
            <dd class="mt-1 text-surface-600 dark:text-surface-300">
              <span v-if="catalog.planLimit != null">
                {{ t(closable('scopeGuide.optionalLimitAnswer'), {
                  count: catalog.planLimit,
                  enabled: catalog.enabledCount ?? 0,
                }) }}
              </span>
              <span v-else>{{ t(closable('scopeGuide.optionalLimitUnknown')) }}</span>
            </dd>
          </div>
          <div v-if="guideOpen">
            <dt class="font-semibold">{{ t('scopeGuide.paidQuestion') }}</dt>
            <dd class="mt-1 text-surface-600 dark:text-surface-300">
              {{ t('scopeGuide.paidAnswer') }}
              <GuardedLink :to="`/billing/plans?scope=${scopeType}&slug=${encodeURIComponent(slug)}`" class="ml-1 text-primary underline">
                {{ t('scopeGuide.viewPlans') }}
              </GuardedLink>
            </dd>
          </div>
          <div v-if="storageVisible" data-testid="scope-guide-storage">
            <dt class="font-semibold">{{ t('scopeGuide.storageQuestion') }}</dt>
            <dd class="mt-1 text-surface-600 dark:text-surface-300">
              <span v-if="storage">
                {{ t('scopeGuide.storageUsage', {
                  used: formatBytes(storage.usedBytes),
                  included: formatBytes(storage.includedBytes),
                }) }}
                <span v-if="storage.maxBytes != null" class="ml-1">
                  {{ t('scopeGuide.storageMax', { max: formatBytes(storage.maxBytes) }) }}
                </span>
              </span>
              <span v-else>{{ t('scopeGuide.storageDynamic') }}</span>
              <GuardedLink to="/settings/storage" class="ml-1 text-primary underline">
                {{ t('scopeGuide.viewStorage') }}
              </GuardedLink>
            </dd>
          </div>
        </dl>
      </SectionCard>

      <SectionCard :title="t(`scopeGuide.${scopeKey}.qaTitle`)">
        <dl class="space-y-4 text-sm">
          <div v-for="index in qaIndexes" :key="index">
            <dt class="font-semibold">{{ t(`scopeGuide.${scopeKey}.qa${index}Question`) }}</dt>
            <dd class="mt-1 text-surface-600 dark:text-surface-300">
              {{ t(guideKey(`qa${index}Answer`)) }}
            </dd>
          </div>
        </dl>
      </SectionCard>
    </template>
  </div>
</template>
