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
const loading = ref(true)
const loadError = ref(false)
let loadRequestId = 0

const scopeKey = computed(() => props.scopeType === 'team' ? 'team' : 'organization')
// 開放側の案内（有料の札・料金の Q&A・プランへの導線・範囲外の語）は、公開フラグとカタログの表示版の
// 両方が開放のときだけ出す。閉鎖・未取得・失敗・食い違い・再同期中は閉鎖側（fail-closed。陣 A4-7 T5）。
const guideOpen = computed(() => scopeOpen.value && catalogView.value === 'OPEN')
// 閉鎖側では、BE が範囲外を除いた応答（CLOSED）の項目だけを描く。
const featuresAvailable = computed(() => guideOpen.value || catalogView.value === 'CLOSED')
const modules = computed<ModuleCatalogItem[]>(() =>
  featuresAvailable.value ? catalog.value?.modules ?? [] : [],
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
  storage.value = null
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
    // 公開フラグが食い違う（未取得を含む）なら取り直す。
    void syncClosure(result.view)
  }
  catch {
    if (requestId === loadRequestId) {
      loadError.value = true
      loading.value = false
    }
    return
  }

  try {
    const usages = await storageApi.getMyStorageUsage()
    if (requestId === loadRequestId) {
      storage.value = usages.find(usage =>
        usage.scopeType === (requestedScopeType === 'team' ? 'TEAM' : 'ORGANIZATION')
        && usage.slug === requestedSlug,
      ) ?? null
    }
  }
  catch {
    // 機能案内は表示し、容量は専用画面への導線で確認できるようにする。
  }
  finally {
    if (requestId === loadRequestId) loading.value = false
  }
}

watch(() => [props.scopeType, props.slug] as const, loadGuide)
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
          <div>
            <dt class="font-semibold">{{ t('scopeGuide.storageQuestion') }}</dt>
            <dd class="mt-1 text-surface-600 dark:text-surface-300">
              <span v-if="storage">
                {{ t(closable('scopeGuide.storageUsage'), {
                  used: formatBytes(storage.usedBytes),
                  included: formatBytes(storage.includedBytes),
                }) }}
                <span v-if="storage.maxBytes != null" class="ml-1">
                  {{ t('scopeGuide.storageMax', { max: formatBytes(storage.maxBytes) }) }}
                </span>
              </span>
              <span v-else>{{ t(closable('scopeGuide.storageDynamic')) }}</span>
              <NuxtLink to="/settings/storage" class="ml-1 text-primary underline">
                {{ t('scopeGuide.viewStorage') }}
              </NuxtLink>
            </dd>
          </div>
        </dl>
      </SectionCard>

      <SectionCard :title="t(`scopeGuide.${scopeKey}.qaTitle`)">
        <dl class="space-y-4 text-sm">
          <div v-for="index in 3" :key="index">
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
