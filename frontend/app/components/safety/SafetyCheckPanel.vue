<script setup lang="ts">
import type { SafetyCheck } from '~/types/safety'
import { safetyResponseRate } from '~/utils/safetyCheck'

/**
 * チーム・組織で共通の安否確認の本文（一覧・発動・詳細）。CMP-261226-0027。
 * アクセスゲートとレイアウトは各ページが持ち、ゲートを通ったあとにだけこの部品を描く。
 * 選択は URL の `?check={id}` を唯一の状態とし、通知のリンク・再読込・戻るでも同じ表示になる。
 */
const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  slug: string
}>()

const isTeam = props.scopeType === 'TEAM'
const listErrorTestid = isTeam ? 'safety-team-list-error-state' : 'safety-org-list-error-state'

const route = useRoute()
const safetyApi = useSafetyCheckApi()
const { notifyFailure } = useSafetyCheckFailure()
const { resolveScopeNumericIdAndName } = useScopeNumericId()
const { isAdminOrDeputy, roleName, roleResolved, loadPermissions } = useRoleAccess(isTeam ? 'team' : 'organization', props.slug)
const { formatDateTime } = useDatetime()

const checks = ref<SafetyCheck[]>([])
/** 安否確認 API は数値 ID のみ受ける（slug は 400）。解決できるまで発動と詳細は出さない。 */
const scopeId = ref<number | null>(null)
/** 通知の文面と揃える正式名。ID の解決で取った詳細から出すので、見られないスコープの名前は入らない。 */
const scopeName = ref<string | null>(null)
const loading = ref(true)
/** 取得失敗は「履歴なし」ではない。空状態へフォールバックせずエラー状態を出す。 */
const loadError = ref<unknown>(null)
const showTriggerDialog = ref(false)
const detailPane = ref<HTMLElement | null>(null)

const selectedCheckId = computed(() => {
  const value = route.query?.check
  if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return null
  const id = Number(value)
  return Number.isSafeInteger(id) ? id : null
})

let requestSeq = 0

async function fetchChecks(): Promise<SafetyCheck[]> {
  if (!roleResolved.value || roleName.value === null) {
    // 役割が分からないまま進むと、管理者を一般メンバーとして表示してしまう
    const role = await loadPermissions()
    if (!role.ok) throw role.error
  }
  if (scopeId.value === null) {
    const scope = await resolveScopeNumericIdAndName(props.scopeType, props.slug)
    scopeId.value = scope.id
    scopeName.value = scope.name
  }
  return (await safetyApi.listSafetyChecks({ scopeType: props.scopeType, scopeId: scopeId.value, size: 20 })).data
}

async function runLoad() {
  // 送信中に画面を離れたあとの取り直しは要らない
  if (unmounted) return
  const seq = ++requestSeq
  loading.value = true
  loadError.value = null
  try {
    const loaded = await fetchChecks()
    if (seq === requestSeq) checks.value = loaded
  } catch (error) {
    if (seq !== requestSeq) return
    checks.value = []
    loadError.value = error
    notifyFailure(error, 'safetyCheck.load_failed')
  } finally {
    if (seq === requestSeq) loading.value = false
  }
}

let latestLoad: Promise<void> = Promise.resolve()

function loadChecks(): Promise<void> {
  latestLoad = runLoad()
  return latestLoad
}

/** 進行中の一覧の取得を待ち、その失敗を返す（成功なら null）。詳細が同じ原因の失敗を二重に知らせないために使う。 */
async function listFailure(): Promise<unknown> {
  let awaited: Promise<void>
  do {
    awaited = latestLoad
    await awaited
  } while (awaited !== latestLoad)
  return loadError.value
}

async function selectCheck(checkId: number) {
  await navigateTo({ path: route.path, query: { ...route.query, check: String(checkId) } })
  // 1 列表示（lg 未満）では詳細が一覧の上に入るので、選んだ結果が見える位置まで戻す
  if (window.matchMedia('(min-width: 1024px)').matches) return
  await nextTick()
  detailPane.value?.scrollIntoView({ block: 'start' })
}

async function onTriggered(checkId: number) {
  await Promise.all([loadChecks(), selectCheck(checkId)])
}

onMounted(loadChecks)

let unmounted = false
onBeforeUnmount(() => {
  unmounted = true
  requestSeq++
})
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('safetyCheck.title')">
        <template v-if="scopeName" #subtitle>
          <span data-testid="safety-scope-name">{{ $t(`safetyCheck.scope_type.${scopeType}`) }} {{ scopeName }}</span>
        </template>
      </PageHeader>
      <Button
        v-if="isAdminOrDeputy && scopeId !== null"
        :label="$t('safetyCheck.start')"
        icon="pi pi-exclamation-triangle"
        severity="danger"
        data-testid="safety-check-start"
        @click="showTriggerDialog = true"
      />
    </div>

    <div class="grid grid-cols-1 gap-6 lg:grid-cols-3">
      <!-- 一覧（取り直しの間は、表示中の一覧を残す） -->
      <div class="min-w-0">
        <div v-if="loading && checks.length === 0" class="space-y-2">
          <Skeleton v-for="i in 3" :key="i" height="4rem" />
        </div>
        <DashboardErrorState v-else-if="loadError" :error="loadError" :testid="listErrorTestid" @retry="loadChecks" />
        <ul v-else-if="checks.length > 0" class="space-y-2">
          <li v-for="check in checks" :key="check.id">
            <button
              type="button"
              class="block w-full rounded-lg border border-surface-300 p-3 text-left transition-all hover:shadow-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary dark:border-surface-600"
              :class="{ 'border-primary bg-primary/5': selectedCheckId === check.id }"
              :aria-current="selectedCheckId === check.id ? 'true' : undefined"
              :data-testid="`safety-check-item-${check.id}`"
              @click="selectCheck(check.id)"
            >
              <span class="flex items-start justify-between gap-2">
                <span class="min-w-0 break-words text-sm font-medium" data-testid="safety-check-title">
                  <span v-if="check.isDrill" class="text-yellow-600">{{ $t('safetyCheck.drill') }}</span>
                  {{ check.title }}
                </span>
                <Tag
                  class="shrink-0 whitespace-nowrap"
                  :value="check.status === 'ACTIVE' ? $t('safetyCheck.active') : $t('safetyCheck.closed')"
                  :severity="check.status === 'ACTIVE' ? 'danger' : 'secondary'"
                  rounded
                />
              </span>
              <span class="mt-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-surface-500">
                <span>{{ formatDateTime(check.createdAt) }}</span>
                <span v-if="isAdminOrDeputy">{{
                  $t('safetyCheck.list_rate', { rate: safetyResponseRate(check.respondedCount ?? 0, check.totalTargetCount) })
                }}</span>
                <Tag
                  v-else
                  :value="check.myResponse ? $t('safetyCheck.responded') : $t('safetyCheck.results.unresponded')"
                  :severity="check.myResponse ? 'success' : 'warn'"
                  rounded
                />
              </span>
            </button>
          </li>
        </ul>
        <DashboardEmptyState v-else icon="pi pi-shield" :message="$t('safetyCheck.empty')" />
      </div>

      <!-- 詳細。1 列表示では、通知から開いた人がすぐ回答できるよう一覧より上に出す -->
      <div
        ref="detailPane"
        class="min-w-0 scroll-mt-20 lg:order-none lg:col-span-2"
        :class="{ 'order-first': selectedCheckId !== null }"
      >
        <SectionCard v-if="selectedCheckId !== null && scopeId !== null && roleName !== null">
          <SafetyCheckDetail
            :check-id="selectedCheckId"
            :scope-type="scopeType"
            :scope-id="scopeId"
            :scope-name="scopeName"
            :can-manage="isAdminOrDeputy"
            :reload-list="loadChecks"
            :list-failure="listFailure"
          />
        </SectionCard>
        <SectionCard v-else-if="selectedCheckId === null">
          <DashboardEmptyState icon="pi pi-shield" :message="$t('safetyCheck.select')" />
        </SectionCard>
      </div>
    </div>

    <SafetyCheckTrigger
      v-if="scopeId !== null"
      v-model:visible="showTriggerDialog"
      :scope-type="scopeType"
      :scope-id="scopeId"
      @triggered="onTriggered"
    />
  </div>
</template>
