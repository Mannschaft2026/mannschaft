<script setup lang="ts">
import type { ChartPhoto, ChartPhotoType } from '~/types/chart'

const props = defineProps<{
  photos: ChartPhoto[]
  /** 写真追加の入口を出すか（ADMIN/DEPUTY_ADMIN のみ） */
  canUpload?: boolean
  /** アップロード中（ALIC-1）。追加の入口を無効にする */
  uploading?: boolean
}>()

const emit = defineEmits<{
  upload: [file: File, type: ChartPhotoType]
}>()

const { t } = useI18n()

const groups = computed(() => [
  {
    type: 'BEFORE' as const,
    label: t('chartRecord.photo.before'),
    addLabel: t('chartRecord.photo.addBefore'),
    photos: props.photos.filter(p => p.photoType === 'BEFORE'),
  },
  {
    type: 'AFTER' as const,
    label: t('chartRecord.photo.after'),
    addLabel: t('chartRecord.photo.addAfter'),
    photos: props.photos.filter(p => p.photoType === 'AFTER'),
  },
])

function handleUpload(event: Event, type: ChartPhotoType) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (file) emit('upload', file, type)
  // 同じファイルを選び直しても change が発火するよう選択を消す
  input.value = ''
}
</script>

<template>
  <div data-testid="chart-photos">
    <h4 class="mb-3 text-sm font-medium">{{ t('chartRecord.photo.title') }}</h4>
    <div class="grid gap-4 md:grid-cols-2">
      <div v-for="group in groups" :key="group.type" class="min-w-0">
        <p class="mb-2 text-xs font-medium text-surface-500">{{ group.label }}</p>
        <div class="grid grid-cols-2 gap-2">
          <img
            v-for="photo in group.photos"
            :key="photo.id"
            :data-testid="`chart-photo-${photo.id}`"
            :src="photo.signedUrl"
            :alt="photo.note || group.label"
            class="h-32 w-full rounded-lg object-cover"
          >
        </div>
        <label v-if="props.canUpload" class="mt-2 inline-block cursor-pointer">
          <input
            :data-testid="`chart-photo-input-${group.type}`"
            type="file"
            accept="image/*"
            class="hidden"
            :disabled="props.uploading"
            @change="handleUpload($event, group.type)"
          >
          <Button
            :label="group.addLabel"
            icon="pi pi-camera"
            size="small"
            severity="secondary"
            outlined
            as="span"
            :loading="props.uploading"
            :disabled="props.uploading"
          />
        </label>
      </div>
    </div>
  </div>
</template>
