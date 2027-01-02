<script setup lang="ts">
import { isCancellableApplication } from '~/composables/parking/useParkingApplicationFlow'
import type { ApplicationResponse } from '~/types/parking'

const props = defineProps<{
  applications: ApplicationResponse[]
  total: number
  /** 0 始まり */
  page: number
  rows: number
  /** 区画 ID → 区画番号 */
  spaceNumbers: Record<number, string>
  /** 車両 ID → 表示名 */
  vehicleLabels: Record<number, string>
  /** ログイン中の本人。他人の申請（管理者の全件表示時）には取消を出さない。 */
  currentUserId: number | null
  canManage?: boolean
  managementDisabled?: boolean
}>()

const emit = defineEmits<{
  cancel: [app: ApplicationResponse]
  approve: [app: ApplicationResponse]
  reject: [app: ApplicationResponse]
  page: [page: number]
}>()

const { t, te } = useI18n()
const { formatDateTime } = useDatetime()

function statusLabel(status: string | undefined): string {
  if (!status) return ''
  const key = `parking.applications.status.${status}`
  return te(key) ? t(key) : status
}

function statusClass(status: string | undefined): string {
  switch (status) {
    case 'APPROVED':
      return 'bg-green-100 text-green-700 dark:bg-green-900/30 dark:text-green-300'
    case 'REJECTED':
      return 'bg-red-100 text-red-700 dark:bg-red-900/30 dark:text-red-300'
    case 'PENDING':
    case 'LOTTERY_PENDING':
      return 'bg-amber-100 text-amber-700 dark:bg-amber-900/30 dark:text-amber-300'
    default:
      return 'bg-surface-100 text-surface-500 dark:bg-surface-700 dark:text-surface-300'
  }
}

function canCancel(app: ApplicationResponse): boolean {
  return isCancellableApplication(app) && props.currentUserId != null && app.userId === props.currentUserId
}

function spaceName(app: ApplicationResponse): string {
  return app.space?.spaceNumber ?? (app.spaceId != null ? props.spaceNumbers[app.spaceId] : undefined) ?? `#${app.spaceId}`
}
function vehicleName(app: ApplicationResponse): string {
  if (app.vehicle?.nickname || app.vehicle?.vehicleType) {
    const kind = app.vehicle.vehicleType
    const key = `parking.vehicle.kind.${kind}`
    return [app.vehicle.nickname, kind && te(key) ? t(key) : null].filter(Boolean).join(' / ') || t('parking.applications.otherVehicle')
  }
  const label = app.vehicleId != null ? props.vehicleLabels[app.vehicleId] : undefined
  if (label) return label
  // 他の利用者の車両名は取得できないため、ID を生表示せず汎用ラベルにする
  if (props.currentUserId != null && app.userId !== props.currentUserId) return t('parking.applications.otherVehicle')
  return `#${app.vehicleId}`
}
</script>

<template>
  <div>
    <ul class="divide-y divide-surface-200 dark:divide-surface-700">
      <li
        v-for="app in applications"
        :key="app.id"
        class="flex flex-wrap items-start justify-between gap-2 py-3"
        data-testid="parking-application"
      >
        <div class="min-w-0 space-y-0.5">
          <p class="font-medium">
            {{ spaceName(app) }}
            <span
              :class="statusClass(app.status)"
              class="ml-2 inline-block rounded px-2 py-0.5 text-xs font-medium"
              data-testid="parking-application-status"
              >{{ statusLabel(app.status) }}</span
            >
          </p>
          <p v-if="canManage && app.userId != null" class="text-xs text-surface-500">{{ t('parking.management.applicant') }}: {{ app.user?.displayName || `#${app.userId}` }}</p>
          <p class="text-xs text-surface-500">
            {{ t('parking.applications.vehicle') }}: {{ vehicleName(app) }} /
            {{ formatDateTime(app.createdAt) }}
          </p>
          <p v-if="app.message" class="break-words text-xs text-surface-500">{{ app.message }}</p>
          <p v-if="app.status === 'REJECTED' && app.rejectionReason" class="break-words text-xs text-red-600">
            {{ t('parking.applications.rejectionReason', { reason: app.rejectionReason }) }}
          </p>
        </div>
        <div v-if="canManage && isCancellableApplication(app)" class="flex gap-2">
          <Button :label="t('parking.management.approve')" data-testid="parking-application-approve" :disabled="managementDisabled" @click="emit('approve', app)" />
          <Button :label="t('parking.management.reject')" data-testid="parking-application-reject" :disabled="managementDisabled" @click="emit('reject', app)" />
        </div>
        <Button
          v-if="canCancel(app)"
          :label="t('parking.applications.cancel')"
          severity="danger"
          outlined
          class="min-h-11 min-w-11"
          data-testid="parking-application-cancel"
          :disabled="managementDisabled"
          @click="emit('cancel', app)"
        />
      </li>
    </ul>
    <Paginator
      v-if="total > rows"
      :first="page * rows"
      :rows="rows"
      :total-records="total"
      @page="(e: { page: number }) => { if (!managementDisabled) emit('page', e.page) }"
    />
  </div>
</template>
