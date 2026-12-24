<script setup lang="ts">
import dayjs from 'dayjs'
import type { MemberResponse } from '~/types/member'
import type { ServiceRecordResponse } from '~/types/service'
import { getApiErrorCode } from '~/utils/loadError'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getRecords, createRecord } = useServiceRecordApi()
const { getAllMembers } = useTeamApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { userTimezone } = useDatetime()

const records = ref<ServiceRecordResponse[]>([])
const loading = ref(false)

const showCreateDialog = ref(false)
const saving = ref(false)
function emptyForm() {
  return {
    // 別の人の記録を自分に付ける誤りを防ぐため、対象者は既定値を持たせない
    memberUserId: null as number | null,
    serviceDate: dayjs().tz(userTimezone.value).format('YYYY-MM-DD'),
    title: '',
    note: '',
  }
}
const form = ref(emptyForm())

/** 対象者の候補。BE の検証（在籍する正式メンバー。満たさなければ 422 SERVICE_RECORD_012）に合わせ、サポーターとゲストを除く。 */
const REGULAR_ROLES = ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER']
const memberOptions = ref<MemberResponse[]>([])
const membersLoading = ref(false)
const memberError = ref<'member_required' | 'member_invalid' | null>(null)
watch(() => form.value.memberUserId, () => { memberError.value = null })
const titleError = ref(false)
watch(() => form.value.title, () => { titleError.value = false })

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
  form.value = emptyForm()
  memberError.value = null
  titleError.value = false
  showCreateDialog.value = true
  void loadMembers()
}

async function loadMembers() {
  membersLoading.value = true
  try {
    const res = await getAllMembers(teamSlug)
    memberOptions.value = res.data.filter(m => REGULAR_ROLES.includes(m.roleName))
  } catch {
    notification.error(t('teamBusiness.service_record.member_load_failed'))
  } finally {
    membersLoading.value = false
  }
}

async function handleCreate() {
  const { memberUserId } = form.value
  if (memberUserId === null) memberError.value = 'member_required'
  titleError.value = !form.value.title.trim()
  if (memberUserId === null || titleError.value) return
  saving.value = true
  try {
    await createRecord(teamSlug, {
      memberUserId,
      serviceDate: form.value.serviceDate,
      title: form.value.title,
      note: form.value.note || undefined,
    })
    notification.success(t('teamBusiness.service_record.created'))
    showCreateDialog.value = false
    await load()
  } catch (e) {
    if (getApiErrorCode(e) === 'SERVICE_RECORD_012') memberError.value = 'member_invalid'
    notification.error(t('teamBusiness.service_record.create_failed'))
  } finally {
    saving.value = false
  }
}

onGateOk(() => load())
</script>

<template>
  <div>
    <ScopeNotFound v-if="gateState === 'notFound'" />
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
        <Avatar :label="rec.memberDisplayName?.charAt(0) || '?'" shape="circle" />
        <div class="min-w-0 flex-1">
          <h3 class="text-sm font-semibold">{{ rec.title }}</h3>
          <div class="flex flex-wrap items-center gap-x-2 text-xs text-surface-400">
            <span>{{ rec.memberDisplayName || $t('teamBusiness.service_record.member_unknown') }}</span>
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
          <label for="service-record-member" class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.member') }} <span class="text-red-500">*</span></label>
          <Select
            v-model="form.memberUserId"
            input-id="service-record-member"
            data-testid="service-record-member"
            :options="memberOptions"
            option-label="displayName"
            option-value="userId"
            filter
            :loading="membersLoading"
            :invalid="memberError !== null"
            :placeholder="$t('teamBusiness.service_record.form.member_placeholder')"
            class="w-full"
          />
          <small v-if="memberError" role="alert" class="text-red-500">{{ $t(`teamBusiness.service_record.${memberError}`) }}</small>
        </div>
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.title" :placeholder="$t('teamBusiness.service_record.form.name_placeholder')" :invalid="titleError" class="w-full" />
          <small v-if="titleError" role="alert" class="text-red-500">{{ $t('teamBusiness.service_record.title_required') }}</small>
        </div>
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.date') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.serviceDate" type="date" class="w-full" />
        </div>
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('teamBusiness.service_record.form.memo') }}</label>
          <Textarea v-model="form.note" rows="3" class="w-full" />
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
