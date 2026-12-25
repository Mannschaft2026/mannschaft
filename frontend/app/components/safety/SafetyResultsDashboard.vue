<script setup lang="ts">
const props = defineProps<{
  checkId: number
}>()

const safetyApi = useSafetyCheckApi()
const notification = useNotification()
const { t } = useI18n()

interface Results {
  safetyCheck: {
    id: number
    title: string
    status: string
    isDrill: boolean
    responseStats: {
      total: number
      responded: number
      safe: number
      needSupport: number
      other: number
      responseRate: number
    }
    createdAt: string
    closedAt: string | null
  }
  responses: Array<{
    id: number
    userId: number
    displayName: string
    avatarUrl: string | null
    status: string
    message: string | null
    respondedAt: string
  }>
  unrespondedMembers: Array<{ userId: number; displayName: string; avatarUrl: string | null }>
  followups: Array<{
    id: number
    responseId: number
    userId: number
    displayName: string
    status: string
    note: string | null
  }>
}

const results = ref<Results | null>(null)
const loading = ref(true)

async function loadResults() {
  loading.value = true
  try {
    const res = await safetyApi.getSafetyCheckResults(props.checkId)
    results.value = res.data as Results
  } catch {
    notification.error(t('safetyCheck.results.load_failed'))
  } finally {
    loading.value = false
  }
}

async function closeSafetyCheck() {
  if (!confirm(t('safetyCheck.results.end_confirm'))) return
  try {
    await safetyApi.closeSafetyCheck(props.checkId)
    notification.success(t('safetyCheck.results.ended'))
    await loadResults()
  } catch {
    notification.error(t('safetyCheck.results.end_failed'))
  }
}

async function sendReminder() {
  try {
    await safetyApi.sendReminder(props.checkId)
    notification.success(t('safetyCheck.results.reminded'))
  } catch {
    notification.error(t('safetyCheck.results.remind_failed'))
  }
}

const responseRate = computed(() => results.value?.safetyCheck.responseStats.responseRate ?? 0)

onMounted(loadResults)
</script>

<template>
  <div v-if="loading" class="space-y-4">
    <Skeleton height="4rem" />
    <Skeleton height="8rem" />
  </div>

  <div v-else-if="results" class="space-y-6">
    <!-- ヘッダー -->
    <div class="flex flex-wrap items-start justify-between gap-2">
      <div>
        <h2 class="text-xl font-bold">
          <span v-if="results.safetyCheck.isDrill" class="text-yellow-600">{{ $t('safetyCheck.drill') }}</span>
          {{ results.safetyCheck.title }}
        </h2>
        <Tag
          :value="results.safetyCheck.status === 'ACTIVE' ? $t('safetyCheck.active') : $t('safetyCheck.closed')"
          :severity="results.safetyCheck.status === 'ACTIVE' ? 'danger' : 'secondary'"
          rounded
        />
      </div>
      <div v-if="results.safetyCheck.status === 'ACTIVE'" class="flex flex-wrap gap-2">
        <Button
          :label="$t('safetyCheck.results.remind')"
          icon="pi pi-bell"
          size="small"
          outlined
          @click="sendReminder"
        />
        <Button
          :label="$t('safetyCheck.results.end')"
          icon="pi pi-times"
          size="small"
          severity="secondary"
          @click="closeSafetyCheck"
        />
      </div>
    </div>

    <!-- 回答率 -->
    <div class="grid grid-cols-2 gap-4 md:grid-cols-5">
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600">
        <p class="text-2xl font-bold text-primary">{{ Math.round(responseRate) }}%</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.results.rate') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600">
        <p class="text-2xl font-bold text-green-600">
          {{ results.safetyCheck.responseStats.safe }}
        </p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.response.SAFE') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600">
        <p class="text-2xl font-bold text-red-600">
          {{ results.safetyCheck.responseStats.needSupport }}
        </p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.response.NEED_SUPPORT') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600">
        <p class="text-2xl font-bold text-yellow-600">
          {{ results.safetyCheck.responseStats.other }}
        </p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.response.OTHER') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600">
        <p class="text-2xl font-bold text-surface-400">{{ results.unrespondedMembers.length }}</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.results.unresponded') }}</p>
      </div>
    </div>

    <!-- 回答一覧 -->
    <div>
      <h3 class="mb-2 text-sm font-semibold">{{ $t('safetyCheck.results.responses') }}</h3>
      <div class="space-y-2">
        <div
          v-for="res in results.responses"
          :key="res.id"
          class="flex items-center gap-3 rounded-lg border border-surface-300 p-3 dark:border-surface-600"
        >
          <Avatar
            :image="res.avatarUrl ?? undefined"
            :label="res.avatarUrl ? undefined : res.displayName.charAt(0)"
            shape="circle"
          />
          <div class="min-w-0 flex-1">
            <p class="text-sm font-medium">{{ res.displayName }}</p>
            <p v-if="res.message" class="truncate text-xs text-surface-500">{{ res.message }}</p>
          </div>
          <Tag
            :value="
              res.status === 'SAFE' ? $t('safetyCheck.response.SAFE') : res.status === 'NEED_SUPPORT' ? $t('safetyCheck.response.NEED_SUPPORT') : $t('safetyCheck.response.OTHER')
            "
            :severity="
              res.status === 'SAFE' ? 'success' : res.status === 'NEED_SUPPORT' ? 'danger' : 'warn'
            "
            rounded
          />
        </div>
      </div>
    </div>

    <!-- 未回答者 -->
    <div v-if="results.unrespondedMembers.length > 0">
      <h3 class="mb-2 text-sm font-semibold text-red-600">
        {{ $t('safetyCheck.results.unresponded_count', { count: results.unrespondedMembers.length }) }}
      </h3>
      <div class="flex flex-wrap gap-2">
        <div
          v-for="member in results.unrespondedMembers"
          :key="member.userId"
          class="flex items-center gap-2 rounded-full bg-red-50 px-3 py-1 dark:bg-red-900/20"
        >
          <Avatar
            :image="member.avatarUrl ?? undefined"
            :label="member.avatarUrl ? undefined : member.displayName.charAt(0)"
            shape="circle"
            size="small"
          />
          <span class="text-sm">{{ member.displayName }}</span>
        </div>
      </div>
    </div>
  </div>
</template>
