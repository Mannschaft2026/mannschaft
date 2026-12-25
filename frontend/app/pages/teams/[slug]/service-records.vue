<script setup lang="ts">
import dayjs from 'dayjs'
import type { ServiceRecordResponse } from '~/types/service'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getRecords, createRecord } = useServiceRecordApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const authStore = useAuthStore()
const { userTimezone } = useDatetime()

const records = ref<ServiceRecordResponse[]>([])
const loading = ref(false)

const showCreateDialog = ref(false)
const saving = ref(false)
const form = ref({
  targetUserId: authStore.currentUser?.id ?? 0,
  serviceDate: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
  title: '',
  body: '',
})

async function load() {
  loading.value = true
  try {
    const res = await getRecords(teamSlug)
    records.value = res.data
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('teamBusiness.service_record.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  form.value = {
    targetUserId: authStore.currentUser?.id ?? 0,
    serviceDate: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
    title: '',
    body: '',
  }
  showCreateDialog.value = true
}

async function handleCreate() {
  if (!form.value.title.trim()) return
  saving.value = true
  try {
    await createRecord(teamSlug, {
      targetUserId: form.value.targetUserId,
      serviceDate: form.value.serviceDate,
      title: form.value.title,
      body: form.value.body || undefined,
    })
    notification.success(t('teamBusiness.service_record.created'))
    showCreateDialog.value = false
    await load()
  } catch {
    notification.error(t('teamBusiness.service_record.create_failed'))
  } finally {
    saving.value = false
  }
}

onGateOk(() => load())
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('teamBusiness.service_record.title')" />
      <Button :label="$t('teamBusiness.service_record.add')" icon="pi pi-plus" size="small" class="shrink-0 whitespace-nowrap" @click="openCreateDialog" />
    </div>

    <PageLoading v-if="loading" size="40px" />

    <div v-else class="flex flex-col gap-2">
      <SectionCard
        v-for="rec in records"
        :key="rec.id"
        class="flex items-center gap-4"
      >
        <Avatar :label="rec.targetUser?.displayName?.charAt(0) || '?'" shape="circle" />
        <div class="min-w-0 flex-1">
          <h3 class="text-sm font-semibold">{{ rec.title }}</h3>
          <div class="flex flex-wrap items-center gap-x-2 text-xs text-surface-400">
            <span>{{ rec.targetUser?.displayName }}</span>
            <span>{{ rec.serviceDate }}</span>
            <span
              class="rounded px-1.5 py-0.5"
              :class="
                rec.status === 'CONFIRMED'
                  ? 'bg-green-100 text-green-700'
                  : 'bg-surface-100 text-surface-600'
              "
              >{{ rec.status === 'CONFIRMED' ? $t('teamBusiness.service_record.confirmed') : $t('teamBusiness.service_record.draft') }}</span
            >
          </div>
        </div>
      </SectionCard>
      <DashboardEmptyState
        v-if="records.length === 0"
        icon="pi pi-list"
        :message="$t('teamBusiness.service_record.empty')"
      />
    </div>

    <Dialog v-model:visible="showCreateDialog" modal :header="$t('teamBusiness.service_record.form.title')" :style="{ width: '28rem' }">
      <div class="flex flex-col gap-4 py-2">
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.title" :placeholder="$t('teamBusiness.service_record.form.name_placeholder')" class="w-full" />
        </div>
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.date') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.serviceDate" type="date" class="w-full" />
        </div>
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.memo') }}</label>
          <Textarea v-model="form.body" rows="3" class="w-full" />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" text :disabled="saving" @click="showCreateDialog = false" />
        <Button :label="$t('teamBusiness.common.register')" icon="pi pi-check" :loading="saving" @click="handleCreate" />
      </template>
    </Dialog>
  </div>
    </template>
  </div>
</template>
