<script setup lang="ts">
import type { ReportResponse, InternalNoteResponse } from '~/types/admin-report'

const props = defineProps<{
  report: ReportResponse | null
  notes: InternalNoteResponse[]
  /** メモ取得に失敗したか（0 件との区別用） */
  notesError?: boolean
  /** メモ取得中か */
  notesLoading?: boolean
  /** 更新系操作の処理中（連打防止） */
  busy?: boolean
  statusSeverity: (status: string) => string
}>()

/**
 * 状態ごとの操作:
 * - 解決済み（RESOLVED）: 復元（解決の取り消し。restore-content）
 * - 対応中・未対応など（非 RESOLVED）: 非表示にする / 非表示中なら解除する（hide-content / unhide-content）
 * - 却下（DISMISSED）: 新たに非表示にはしないが、非表示のまま残っていれば解除できる
 */
/**
 * 実際に対象コンテンツの非表示処理が実装されている対象種別。
 * BE の ContentReportService#hideContent / unhideContent は RECRUITMENT_LISTING にだけ
 * RecruitmentListingModerationService を呼ぶ。他の種別は通報の contentHidden フラグが変わるだけで
 * 対象自体は非表示にならないため、画面に「非表示」操作・バッジを出さない（「非表示中」と偽らない）。
 * BE が他種別の非表示を実装したらここへ追加する。
 */
const HIDEABLE_TARGET_TYPES: readonly string[] = ['RECRUITMENT_LISTING']
const supportsHide = computed(() => !!props.report && HIDEABLE_TARGET_TYPES.includes(props.report.targetType))
const isResolved = computed(() => props.report?.status === 'RESOLVED')
const isHidden = computed(() => supportsHide.value && props.report?.contentHidden === true)
const canHide = computed(
  () => supportsHide.value && !isHidden.value && !isResolved.value && props.report.status !== 'DISMISSED',
)
const canUnhide = computed(() => isHidden.value && !isResolved.value)

const visible = defineModel<boolean>('visible', { required: true })
const newNote = defineModel<string>('newNote', { required: true })

const { formatDateTime } = useDatetime()

const emit = defineEmits<{
  addNote: []
  hideContent: [id: number]
  unhideContent: [id: number]
  retryNotes: []
  restoreContent: [id: number]
}>()
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="$t('admin_report.detail.header')"
    :style="{ width: '700px' }"
    modal
  >
    <div v-if="report" class="flex flex-col gap-4">
      <div class="grid grid-cols-2 gap-3">
        <div>
          <p class="text-xs text-surface-500">{{ $t('admin_report.detail.target_type') }}</p>
          <p>{{ report.targetType }}</p>
        </div>
        <div>
          <p class="text-xs text-surface-500">{{ $t('admin_report.detail.status') }}</p>
          <Tag :value="report.status" :severity="statusSeverity(report.status)" />
          <Tag
            v-if="isHidden"
            class="ml-1"
            :value="$t('admin_report.detail.hidden_badge')"
            severity="warn"
            data-testid="admin-report-hidden-badge"
          />
        </div>
        <div>
          <p class="text-xs text-surface-500">{{ $t('admin_report.detail.reason') }}</p>
          <p>{{ report.reason }}</p>
        </div>
        <div>
          <p class="text-xs text-surface-500">{{ $t('admin_report.detail.reported_at') }}</p>
          <p class="text-sm">{{ report.createdAt ? formatDateTime(report.createdAt) : '-' }}</p>
        </div>
      </div>
      <div v-if="report.description">
        <p class="text-xs text-surface-500">{{ $t('admin_report.detail.description') }}</p>
        <p class="text-sm">{{ report.description }}</p>
      </div>
      <div class="flex gap-2">
        <Button
          v-if="canHide"
          :label="$t('admin_report.detail.hide_content')"
          size="small"
          severity="warn"
          :loading="busy"
          :disabled="busy"
          data-testid="admin-report-hide-content"
          @click="emit('hideContent', report.id)"
        />
        <Button
          v-if="canUnhide"
          :label="$t('admin_report.detail.unhide_content')"
          size="small"
          severity="info"
          :loading="busy"
          :disabled="busy"
          data-testid="admin-report-unhide-content"
          @click="emit('unhideContent', report.id)"
        />
        <Button
          v-if="isResolved"
          :label="$t('admin_report.detail.restore_content')"
          size="small"
          severity="info"
          :loading="busy"
          :disabled="busy"
          data-testid="admin-report-restore-content"
          @click="emit('restoreContent', report.id)"
        />
      </div>

      <Divider />
      <h3 class="text-sm font-semibold">{{ $t('admin_report.detail.internal_notes') }}</h3>
      <div class="max-h-40 space-y-2 overflow-y-auto">
        <div v-for="note in notesLoading || notesError ? [] : notes" :key="note.id" class="rounded border border-surface-300 p-2">
          <p class="text-sm">{{ note.note }}</p>
          <p class="text-xs text-surface-400">
            {{ note.createdAt ? formatDateTime(note.createdAt) : '-' }}
          </p>
        </div>
        <PageLoading v-if="notesLoading" size="24px" data-testid="admin-report-notes-loading" />
        <DashboardErrorState
          v-else-if="notesError"
          :message="$t('admin_report.detail.notes_load_failed')"
          testid="admin-report-notes-error"
          @retry="emit('retryNotes')"
        />
        <p
          v-else-if="notes.length === 0"
          class="text-sm text-surface-400"
          data-testid="admin-report-notes-empty"
        >
          {{ $t('admin_report.detail.no_notes') }}
        </p>
      </div>
      <div class="flex gap-2">
        <InputText v-model="newNote" :placeholder="$t('admin_report.detail.note_placeholder')" class="flex-1" />
        <Button
          :label="$t('admin_report.detail.add_note')"
          size="small"
          :loading="busy"
          :disabled="busy"
          @click="emit('addNote')"
        />
      </div>
    </div>
  </Dialog>
</template>
