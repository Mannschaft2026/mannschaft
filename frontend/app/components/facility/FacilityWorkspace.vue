<script setup lang="ts">
import type { FacilityBookingResponse, FacilityResponse, TimeRateResponse } from '~/types/facility'

const props = defineProps<{ scopeType: 'team' | 'organization'; scopeId: string; canManage: boolean; canBook: boolean }>()
const { t } = useI18n()
const api = useFacilityApi()
const { markIfDenied } = useScopeNotFound()
const { handleApiError } = useErrorHandler()
const facilities = ref<FacilityResponse[]>([])
const loading = ref(true)
const denied = ref(false)
const loadError = shallowRef<unknown>(null)
const saving = ref(false)
const actionError = ref(false)
const showCreate = ref(false)
const showBooking = ref(false)
const showRates = ref(false)
const selectedId = ref<number | null>(null)
const bookingResult = ref<FacilityBookingResponse | null>(null)
const bookingRates = ref<TimeRateResponse[]>([])
const selectedFacility = computed(() => facilities.value.find(item => item.id === selectedId.value))
const initialFacility = { name: '', facilityType: 'MEETING_ROOM', capacity: 1, ratePerSlot: 0 }
const facility = reactive({ ...initialFacility })
const initialBooking = { bookingDate: '', timeFrom: '', timeTo: '', purpose: '', attendeeCount: 1 }
const booking = reactive({ ...initialBooking })
type RateRow = { dayType: string; timeFrom: string; timeTo: string; ratePerSlot: number }
const rates = ref<RateRow[]>([])
const facilityTypes = ['GUEST_ROOM', 'MEETING_ROOM', 'PARTY_ROOM', 'BBQ_AREA', 'MULTIPURPOSE_HALL', 'KIDS_ROOM', 'FITNESS_ROOM', 'LAUNDRY_ROOM', 'STUDY_ROOM', 'MUSIC_ROOM', 'ROOFTOP', 'OTHER']
const dayTypes = ['WEEKDAY', 'WEEKEND', 'HOLIDAY']
const dayLabel: Record<string, string> = { WEEKDAY: 'weekday', WEEKEND: 'weekend', HOLIDAY: 'holiday' }
const halfHour = (value: string) => /^(?:[01]\d|2[0-3]):(?:00|30)$/.test(value)
const validBooking = computed(() => !!booking.bookingDate && halfHour(booking.timeFrom) && halfHour(booking.timeTo) && booking.timeFrom < booking.timeTo && Number.isInteger(booking.attendeeCount) && booking.attendeeCount >= 1)
const validRates = computed(() => rates.value.length > 0 && rates.value.every(r => dayTypes.includes(r.dayType) && !!r.timeFrom && !!r.timeTo && r.timeFrom < r.timeTo && Number.isFinite(r.ratePerSlot) && r.ratePerSlot >= 0))

async function load() {
  loading.value = true
  loadError.value = null
  denied.value = false
  try {
    facilities.value = (await api.getFacilities(props.scopeType, props.scopeId)).data
  } catch (error) {
    facilities.value = []
    if (markIfDenied(error)) denied.value = true
    else loadError.value = error
  } finally { loading.value = false }
}
async function create() {
  if (saving.value || !props.canManage || !facility.name.trim() || !Number.isInteger(facility.capacity) || facility.capacity < 1 || !Number.isFinite(facility.ratePerSlot) || facility.ratePerSlot < 0) return
  saving.value = true
  actionError.value = false
  try {
    await api.createFacility(props.scopeType, props.scopeId, { ...facility, name: facility.name.trim() })
    closeCreate()
    await load()
  } catch (error) {
    actionError.value = true
    handleApiError(error, 'facility-booking', t('facilityBooking.saveError'))
  } finally { saving.value = false }
}
function openCreate() {
  if (saving.value || !props.canManage) return
  showCreate.value = true
  showRates.value = false
  showBooking.value = false
  actionError.value = false
}
function closeCreate() {
  Object.assign(facility, initialFacility)
  showCreate.value = false
  actionError.value = false
}
async function openBooking(id: number) {
  if (saving.value || !props.canBook) return
  saving.value = true
  actionError.value = false
  try {
    const response = await api.getFacilityRates(props.scopeType, props.scopeId, id)
    if (selectedId.value !== id) {
      Object.assign(booking, initialBooking)
    }
    selectedId.value = id
    bookingRates.value = response.data
    bookingResult.value = null
    showBooking.value = true
    showRates.value = false
    showCreate.value = false
  } catch (error) {
    actionError.value = true
    handleApiError(error, 'facility-booking', t('facilityBooking.loadError'))
  } finally { saving.value = false }
}
async function book() {
  if (saving.value || !props.canBook || !validBooking.value || selectedId.value === null) return
  saving.value = true
  actionError.value = false
  try {
    bookingResult.value = (await api.createBooking(props.scopeType, props.scopeId, { facilityId: selectedId.value, ...booking })).data
    closeBooking()
  } catch (error) {
    actionError.value = true
    handleApiError(error, 'facility-booking', t('facilityBooking.saveError'))
  } finally { saving.value = false }
}
function closeBooking() {
  Object.assign(booking, initialBooking)
  showBooking.value = false
  actionError.value = false
}
async function openRates(id: number) {
  if (!props.canManage || saving.value) return
  saving.value = true
  actionError.value = false
  showRates.value = false
  try {
    const response = await api.getFacilityRates(props.scopeType, props.scopeId, id)
    selectedId.value = id
    rates.value = response.data.map((r: TimeRateResponse) => ({ dayType: r.dayType, timeFrom: r.timeFrom.slice(0, 5), timeTo: r.timeTo.slice(0, 5), ratePerSlot: r.ratePerSlot }))
    showBooking.value = false
    showCreate.value = false
    showRates.value = true
  } catch (error) {
    actionError.value = true
    handleApiError(error, 'facility-booking', t('facilityBooking.saveError'))
  } finally { saving.value = false }
}
function addRate() { rates.value.push({ dayType: 'WEEKDAY', timeFrom: '09:00', timeTo: '17:00', ratePerSlot: 0 }) }
async function saveRates() {
  if (saving.value || !props.canManage || !validRates.value || selectedId.value === null) return
  saving.value = true
  actionError.value = false
  try {
    await api.updateFacilityRates(props.scopeType, props.scopeId, selectedId.value, { rates: rates.value.map(r => ({ ...r })) })
    showRates.value = false
  } catch (error) {
    actionError.value = true
    handleApiError(error, 'facility-booking', t('facilityBooking.saveError'))
  } finally { saving.value = false }
}
onMounted(() => { void load() })
</script>

<template>
  <ScopeNotFound v-if="denied" />
  <section v-else>
    <PageHeader :title="t('facilityBooking.title')" />
    <div v-if="loading" data-testid="facility-loading" role="status"><PageLoading /></div>
    <div v-else-if="loadError" data-testid="facility-error" role="alert">
      <DashboardErrorState :error="loadError" testid="facility" @retry="load" />
    </div>
    <template v-else>
      <Button v-if="canManage" data-testid="facility-create-open" type="button" :disabled="saving" :label="t('facilityBooking.add')" @click="openCreate" />
      <p v-if="actionError" role="alert" class="my-3 text-red-600">{{ t('facilityBooking.saveError') }}</p>
      <form v-if="showCreate && canManage" data-testid="facility-create-form" class="my-4 grid max-w-xl gap-3" @submit.prevent="create">
        <label>{{ t('facilityBooking.name') }} <input v-model="facility.name" data-testid="facility-name" required maxlength="100" class="w-full rounded border p-2"></label>
        <label>{{ t('facilityBooking.type') }} <select v-model="facility.facilityType" data-testid="facility-type" class="w-full rounded border p-2"><option v-for="type in facilityTypes" :key="type" :value="type">{{ t(`facilityBooking.facilityType.${type}`) }}</option></select></label>
        <label>{{ t('facilityBooking.capacity') }} <input v-model.number="facility.capacity" data-testid="facility-capacity" type="number" min="1" required class="w-full rounded border p-2"></label>
        <label>{{ t('facilityBooking.basicRate') }} <input v-model.number="facility.ratePerSlot" data-testid="facility-base-rate" type="number" min="0" required class="w-full rounded border p-2"></label>
        <div class="flex gap-3"><Button data-testid="facility-create-submit" type="submit" :disabled="saving" class="rounded bg-primary px-4 py-2 text-white" :label="t('facilityBooking.create')" /><Button data-testid="facility-create-cancel" type="button" :disabled="saving" :label="t('facilityBooking.cancel')" @click="closeCreate" /></div>
      </form>
      <DashboardEmptyState v-if="facilities.length === 0" data-testid="facility-empty" icon="pi pi-building" :message="t('facilityBooking.empty')" />
      <ul v-else class="my-4 grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
        <li v-for="item in facilities" :key="item.id">
          <SectionCard :title="item.name">
          <p>{{ t('facilityBooking.capacity') }}: {{ item.capacity }}</p>
          <p v-if="item.floor">{{ t('facilityBooking.floor') }}: {{ item.floor }}</p>
          <p v-if="item.ratePerSlot !== null">{{ t('facilityBooking.basicRate') }}: {{ item.ratePerSlot }}</p>
          <p v-if="item.autoApprove">{{ t('facilityBooking.autoApprove') }}</p>
          <div class="mt-3 flex gap-3">
            <Button v-if="item.isActive && canBook" :data-testid="`facility-book-open-${item.id}`" type="button" :disabled="saving" class="rounded border px-3 py-2" :label="t('facilityBooking.book')" @click="openBooking(item.id)" />
            <Button v-if="canManage" :data-testid="`facility-rates-open-${item.id}`" type="button" :disabled="saving" class="rounded border px-3 py-2" :label="t('facilityBooking.rates')" @click="openRates(item.id)" />
          </div>
          </SectionCard>
        </li>
      </ul>
      <form v-if="showBooking && canBook" data-testid="facility-book-form" class="my-4 grid max-w-xl gap-3" @submit.prevent="book">
        <h2 class="font-semibold">{{ selectedFacility?.name }}</h2>
        <p>{{ t('facilityBooking.submitNote') }}</p>
        <p v-if="bookingRates.length === 0">{{ t('facilityBooking.noRates') }}</p>
        <ul v-else>
          <li v-for="rate in bookingRates" :key="rate.id">{{ t(`facilityBooking.${dayLabel[rate.dayType]}`) }}: {{ rate.timeFrom.slice(0, 5) }}–{{ rate.timeTo.slice(0, 5) }} / {{ rate.ratePerSlot }} ({{ t('facilityBooking.ratePerSlot') }})</li>
        </ul>
        <label>{{ t('facilityBooking.date') }} <input v-model="booking.bookingDate" data-testid="facility-date" type="date" required class="w-full rounded border p-2"></label>
        <label>{{ t('facilityBooking.start') }} <input v-model="booking.timeFrom" data-testid="facility-start" type="time" step="1800" required class="w-full rounded border p-2"></label>
        <label>{{ t('facilityBooking.end') }} <input v-model="booking.timeTo" data-testid="facility-end" type="time" step="1800" required class="w-full rounded border p-2"></label>
        <p v-if="booking.timeFrom && booking.timeTo && booking.timeFrom >= booking.timeTo" role="alert">{{ t('facilityBooking.validTime') }}</p>
        <p v-else-if="(booking.timeFrom && !halfHour(booking.timeFrom)) || (booking.timeTo && !halfHour(booking.timeTo))" role="alert">{{ t('facilityBooking.halfHourRequired') }}</p>
        <label>{{ t('facilityBooking.purpose') }} <input v-model="booking.purpose" maxlength="500" class="w-full rounded border p-2"></label>
        <label>{{ t('facilityBooking.attendees') }} <input v-model.number="booking.attendeeCount" type="number" min="1" required class="w-full rounded border p-2"></label>
        <div class="flex gap-3"><Button data-testid="facility-book-submit" type="submit" :disabled="saving || !validBooking" class="rounded bg-primary px-4 py-2 text-white" :label="t('facilityBooking.book')" /><Button data-testid="facility-book-cancel" type="button" :disabled="saving" :label="t('facilityBooking.cancel')" @click="closeBooking" /></div>
      </form>
      <div v-if="bookingResult" data-testid="facility-book-result" role="status" class="my-4 rounded border p-4">
        <p>{{ t('facilityBooking.success') }}</p><p>{{ t('facilityBooking.date') }}: {{ bookingResult.bookingDate }} {{ bookingResult.timeFrom }}–{{ bookingResult.timeTo }}</p><p>{{ t('facilityBooking.totalFee') }}: {{ bookingResult.totalFee }}</p><p>{{ t('facilityBooking.status') }}: {{ bookingResult.status === 'PENDING_APPROVAL' ? t('facilityBooking.pendingApproval') : bookingResult.status === 'CONFIRMED' ? t('facilityBooking.confirmed') : bookingResult.status }}</p>
      </div>
      <form v-if="showRates && canManage" data-testid="facility-rates-form" class="my-4 grid gap-3" @submit.prevent="saveRates">
        <p>{{ t('facilityBooking.ratesDescription') }}</p>
        <p v-if="rates.length === 0">{{ t('facilityBooking.noRates') }}</p>
        <div v-for="(rate, index) in rates" :key="index" :data-testid="`facility-rate-row-${index}`" class="grid gap-2 rounded border p-3 sm:grid-cols-4">
          <label>{{ t('facilityBooking.rateDay') }} <select v-model="rate.dayType" :data-testid="`facility-rate-day-${index}`" class="w-full rounded border p-2"><option v-for="day in dayTypes" :key="day" :value="day">{{ t(`facilityBooking.${dayLabel[day]}`) }}</option></select></label>
          <label>{{ t('facilityBooking.timeFrom') }} <input v-model="rate.timeFrom" :data-testid="`facility-rate-start-${index}`" type="time" step="1800" required class="w-full rounded border p-2"></label>
          <label>{{ t('facilityBooking.timeTo') }} <input v-model="rate.timeTo" :data-testid="`facility-rate-end-${index}`" type="time" step="1800" required class="w-full rounded border p-2"></label>
          <label>{{ t('facilityBooking.ratePerSlot') }} <input v-model.number="rate.ratePerSlot" :data-testid="`facility-rate-value-${index}`" type="number" min="0" required class="w-full rounded border p-2"></label>
          <Button type="button" :disabled="saving" :label="t('facilityBooking.removeRate')" @click="rates.splice(index, 1)" />
        </div>
        <div class="flex gap-3"><Button data-testid="facility-rate-add" type="button" :disabled="saving" :label="t('facilityBooking.addRate')" @click="addRate" /><Button data-testid="facility-rates-submit" type="submit" :disabled="saving || !validRates" class="rounded bg-primary px-4 py-2 text-white" :label="t('facilityBooking.save')" /><Button type="button" :disabled="saving" :label="t('facilityBooking.cancel')" @click="showRates = false" /></div>
      </form>
    </template>
  </section>
</template>
