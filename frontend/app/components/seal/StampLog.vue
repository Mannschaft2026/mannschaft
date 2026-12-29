<script setup lang="ts">
import type { StampLog as StampLogType } from '~/types/seal'

const props = defineProps<{
  userId: number
}>()

const sealApi = useSealApi()
const notification = useNotification()
const { t } = useI18n()
const { formatDateTime } = useDatetime()

const logs = ref<StampLogType[]>([])
const loading = ref(true)
const nextCursor = ref<string | null>(null)

const variantLabel = (v: string) => {
  const map: Record<string, string> = {
    LAST_NAME: t('settings.seal.scope_defaults.variant_last_name'),
    FULL_NAME: t('settings.seal.scope_defaults.variant_full_name'),
    FIRST_NAME: t('settings.seal.scope_defaults.variant_first_name'),
  }
  return map[v] ?? v
}

/** 対象の題名。BE は種別のコードと番号だけを返すので、知っている種別は表示言語の名前にする。 */
function targetLabel(log: StampLogType): string {
  if (log.targetTitle) return log.targetTitle
  const names: Record<string, string> = {
    CIRCULATION: t('settings.seal.history.target_types.CIRCULATION'),
    WORKFLOW: t('settings.seal.history.target_types.WORKFLOW'),
    CHART: t('settings.seal.history.target_types.CHART'),
  }
  return `${names[log.targetType] ?? log.targetType} #${log.targetId}`
}

async function loadLogs() {
  loading.value = true
  try {
    const res = await sealApi.getStampLogs(props.userId, { size: 20 })
    logs.value = res.data
    nextCursor.value = res.meta.nextCursor
  } catch {
    notification.error(t('settings.seal.history.load_failed'))
  } finally {
    loading.value = false
  }
}

async function loadMore() {
  if (!nextCursor.value) return
  try {
    const res = await sealApi.getStampLogs(props.userId, { cursor: nextCursor.value, size: 20 })
    logs.value.push(...res.data)
    nextCursor.value = res.meta.nextCursor
  } catch {
    notification.error(t('settings.seal.history.load_more_failed'))
  }
}

onMounted(loadLogs)
</script>

<template>
  <div>
    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <div v-else-if="logs.length === 0" class="py-8 text-center text-surface-500">
      {{ $t('settings.seal.history.empty') }}
    </div>

    <div v-else>
      <DataTable :value="logs" data-key="id" striped-rows>
        <Column header-class="whitespace-nowrap" :header="$t('settings.seal.history.stamped_at')">
          <template #body="{ data }">
            <span class="whitespace-nowrap">{{ formatDateTime(data.stampedAt) }}</span>
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('settings.seal.history.variant')">
          <template #body="{ data }">
            <!-- 印鑑が削除済みだと variant は null で返る -->
            <Badge v-if="data.variant" :value="variantLabel(data.variant)" severity="secondary" class="whitespace-nowrap" />
            <span v-else>—</span>
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('settings.seal.history.target')">
          <template #body="{ data }">
            <span class="block min-w-28">{{ targetLabel(data) }}</span>
          </template>
        </Column>
        <Column header-class="whitespace-nowrap" :header="$t('settings.seal.history.status')">
          <template #body="{ data }">
            <Badge v-if="data.isRevoked" :value="$t('settings.seal.history.revoked')" severity="danger" class="whitespace-nowrap" />
            <Badge v-else :value="$t('settings.seal.history.valid')" severity="success" class="whitespace-nowrap" />
          </template>
        </Column>
      </DataTable>

      <div v-if="nextCursor" class="mt-4 flex justify-center">
        <Button :label="$t('button.see_more')" severity="secondary" outlined @click="loadMore" />
      </div>
    </div>
  </div>
</template>
