<script setup lang="ts">
import type { EquipmentHistory, EquipmentResponse } from '~/types/equipment'
import type { MemberResponse } from '~/types/member'
import { formatNumericLocalDate } from '~/utils/localDate'

const props = defineProps<{ scopeType: 'team' | 'organization'; scopeId: string; equipmentId: number; canManage: boolean }>()
const emit = defineEmits<{ close: []; changed: [] }>()
const api = useApi()
const auth = useAuthStore()
const equipmentApi = useEquipmentApi()
const organizationApi = useOrganizationApi()
const item = ref<EquipmentResponse | null>(null)
const history = ref<EquipmentHistory[]>([])
const members = ref<{ userId: number; displayName: string }[]>([])
const page = ref(0)
const totalPages = ref(0)
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const membersError = ref(false)
const needsRefresh = ref(false)
const uncertain = ref(false)
const assignedToUserId = ref<number | null>(null)
const quantity = ref<number | null>(1)
const expectedReturnAt = ref('')
const note = ref('')
const returnNote = ref('')
let requestId = 0
const { t, locale } = useI18n()
const { formatDateTime } = useDatetime()

// BE の LocalDateTime はサーバーの Asia/Tokyo 壁時計で返る。
function formatAssignmentTime(value: string): string {
  const normalized = /(?:Z|[+-]\d{2}:?\d{2})$/i.test(value) ? value : `${value}+09:00`
  return formatDateTime(normalized) || value
}

async function refresh() {
  const id = ++requestId
  const requestedPage = page.value
  loading.value = true
  try {
    const [detail, records] = await Promise.all([
      equipmentApi.getEquipment(props.scopeType, props.scopeId, props.equipmentId),
      equipmentApi.getHistory(props.scopeType, props.scopeId, props.equipmentId, requestedPage),
    ])
    if (id !== requestId) return
    item.value = detail.data
    history.value = records.data
    totalPages.value = records.meta.totalPages
    needsRefresh.value = false
    error.value = uncertain.value ? t('equipment.detail.verify_result') : ''
  } catch {
    if (id !== requestId) return
    needsRefresh.value = true
    error.value = t('equipment.detail.refresh_failed')
  } finally {
    if (id === requestId) loading.value = false
  }
}
async function loadMembers() {
  if (!props.canManage) return
  try {
    let candidates: MemberResponse[]
    if (props.scopeType === 'team') {
      const res = await api<{ data: MemberResponse[] }>(`/api/v1/teams/${props.scopeId}/members/all`)
      candidates = res.data
    } else {
      candidates = []
      let memberPage = 0
      let totalPages: number
      do {
        const res = await organizationApi.getMembers(props.scopeId, { page: memberPage, size: 100 })
        candidates.push(...res.data)
        totalPages = res.meta.totalPages
        memberPage++
      } while (memberPage < totalPages)
    }
    members.value = candidates.filter(m => m.displayName && ['ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(m.roleName))
  } catch {
    membersError.value = true
  }
}
async function mutate(action: () => Promise<unknown>, onSuccess: () => void) {
  if (saving.value || loading.value || needsRefresh.value || uncertain.value) return
  saving.value = true
  error.value = ''
  try {
    await action()
    onSuccess()
    emit('changed')
    await refresh()
  } catch (e) {
    const status = (e as { response?: { status?: number } }).response?.status
    if (status && status >= 400 && status < 500) {
      error.value = t('equipment.detail.save_failed')
    } else {
      uncertain.value = true
      needsRefresh.value = true
      error.value = t('equipment.detail.unknown_result')
    }
  } finally {
    saving.value = false
  }
}
async function assign() {
  if (!assignedToUserId.value || !quantity.value || quantity.value < 1 || !Number.isInteger(quantity.value) || quantity.value > (item.value?.availableQuantity ?? 0) || note.value.length > 300) return
  await mutate(() => equipmentApi.assignEquipment(props.scopeType, props.scopeId, props.equipmentId, {
    assignedToUserId: assignedToUserId.value!, quantity: quantity.value!,
    expectedReturnAt: expectedReturnAt.value || undefined,
    note: note.value || undefined,
  }), () => { assignedToUserId.value = null; quantity.value = 1; expectedReturnAt.value = ''; note.value = '' })
}
function returnItem(assignmentId: number) {
  if (returnNote.value.length > 300) return
  void mutate(() => equipmentApi.returnEquipment(props.scopeType, props.scopeId, props.equipmentId, { assignmentId, note: returnNote.value || undefined }), () => { returnNote.value = '' })
}
function changePage(next: number) {
  page.value = next
  void refresh()
}
onMounted(() => { void refresh(); void loadMembers() })
onBeforeUnmount(() => { requestId++ })
</script>

<template>
  <Dialog :visible="true" modal :closable="!saving" :close-on-escape="!saving" :header="item?.name ?? $t('equipment.detail.title')" :style="{ width: '42rem', maxWidth: '95vw' }" data-testid="equipment-detail" @update:visible="emit('close')">
    <div class="flex flex-col gap-4">
      <p v-if="item">{{ $t('teamBusiness.equipment.remaining', { available: item.availableQuantity, total: item.quantity }) }}</p>
      <p v-if="membersError" role="alert" class="text-red-600">{{ $t('equipment.detail.members_failed') }}</p>
      <p v-if="error" role="alert" class="text-red-600">{{ error }}</p>
      <Button v-if="needsRefresh" data-testid="equipment-refresh" :label="$t('equipment.detail.refresh')" :loading="loading" @click="refresh" />
      <Button v-if="uncertain && !needsRefresh" :label="$t('equipment.detail.confirm_checked')" @click="uncertain = false; error = ''" />
      <form v-if="canManage && item" class="flex flex-col gap-2" @submit.prevent="assign">
        <label for="equipment-member">{{ $t('equipment.detail.member') }}</label>
        <select id="equipment-member" v-model="assignedToUserId" required class="w-full rounded border border-surface-300 p-2">
          <option :value="null">{{ $t('equipment.detail.select_member') }}</option>
          <option v-for="member in members" :key="member.userId" :value="member.userId">{{ member.displayName }}</option>
        </select>
        <label for="equipment-quantity">{{ $t('equipment.detail.quantity') }}</label>
        <input id="equipment-quantity" v-model.number="quantity" type="number" required min="1" :max="item.availableQuantity" class="w-full rounded border border-surface-300 p-2">
        <label for="equipment-due">{{ $t('equipment.detail.due') }}</label>
        <input id="equipment-due" v-model="expectedReturnAt" type="date" class="w-full rounded border border-surface-300 p-2">
        <label for="equipment-note">{{ $t('equipment.detail.note') }}</label>
        <textarea id="equipment-note" v-model="note" maxlength="300" class="w-full rounded border border-surface-300 p-2" />
        <Button type="submit" data-testid="equipment-assign" :label="$t('equipment.detail.assign')" :loading="saving" :disabled="loading || needsRefresh || uncertain || !members.length" />
      </form>
      <section data-testid="equipment-history">
        <h3 class="font-semibold">{{ $t('equipment.detail.history') }}</h3>
        <p v-if="loading">{{ $t('equipment.detail.loading') }}</p>
        <p v-else-if="!history.length">{{ $t('equipment.detail.empty') }}</p>
        <ul v-else class="flex flex-col gap-3">
          <li v-for="record in history" :key="record.assignmentId" class="rounded border border-surface-300 p-3">
            <p>{{ record.assignedToDisplayName || members.find(m => m.userId === record.assignedToUserId)?.displayName || (record.assignedToUserId === auth.user?.id ? auth.user?.fullName : null) || $t('equipment.detail.unknown_member') }} · {{ record.quantity }}</p>
            <p>{{ $t('equipment.detail.assigned_at') }}: {{ formatAssignmentTime(record.assignedAt) }}</p>
            <p v-if="record.expectedReturnAt">{{ $t('equipment.detail.due') }}: {{ formatNumericLocalDate(record.expectedReturnAt, locale) }}</p>
            <p v-if="record.note">{{ record.note }}</p>
            <p v-if="record.returnedAt">{{ $t('equipment.detail.returned') }}: {{ formatAssignmentTime(record.returnedAt) }}</p>
            <Button v-else-if="canManage || record.assignedToUserId === auth.user?.id" :data-testid="`equipment-return-${record.assignmentId}`" :label="$t('equipment.detail.return')" :loading="saving" :disabled="loading || needsRefresh || uncertain" @click="returnItem(record.assignmentId)" />
          </li>
        </ul>
        <div v-if="totalPages > 1" class="mt-3 flex gap-2">
          <Button :label="$t('equipment.detail.previous')" :disabled="page === 0 || loading" @click="changePage(page - 1)" />
          <span>{{ page + 1 }} / {{ Math.max(totalPages, 1) }}</span>
          <Button data-testid="equipment-next-page" :label="$t('equipment.detail.next')" :disabled="page + 1 >= totalPages || loading" @click="changePage(page + 1)" />
        </div>
      </section>
      <div v-if="history.some(r => !r.returnedAt && (canManage || r.assignedToUserId === auth.user?.id))" class="flex flex-col gap-1">
        <label for="equipment-return-note">{{ $t('equipment.detail.return_note') }}</label>
        <textarea id="equipment-return-note" v-model="returnNote" maxlength="300" class="w-full rounded border border-surface-300 p-2" />
      </div>
    </div>
  </Dialog>
</template>
