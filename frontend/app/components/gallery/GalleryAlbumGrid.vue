<script setup lang="ts">
import type { GalleryAlbum, GalleryPhoto } from '~/types/gallery'

const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  scopeId: string
}>()

const emit = defineEmits<{
  select: [album: GalleryAlbum]
  create: []
}>()

const { getAlbums } = useGalleryApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { markIfDenied } = useScopeNotFound()

const albums = ref<GalleryAlbum[]>([])
const loading = ref(false)
const loadFailed = ref(false)
const loadError = ref<unknown>(undefined)

// 動画プレーヤーダイアログ
const videoDialogVisible = ref(false)
const selectedVideo = ref<GalleryPhoto | null>(null)

// 要求番号。スコープの切替・再試行で新しい要求が始まったら、遅れて届く古い要求の成功・失敗は捨てる。
let requestSeq = 0

/**
 * 失敗は空表示にせずエラー区画（再試行つき）で出す。5xx の通知は共通処理（useApi）が出す集約トーストが唯一の表示で、
 * ここでは重ねて出さない（トースト＝発生の通知、エラー区画＝再試行できる状態、と役割を分ける）。
 */
async function loadAlbums() {
  const seq = ++requestSeq
  loading.value = true
  loadFailed.value = false
  loadError.value = undefined
  albums.value = []
  try {
    const id = await resolveScopeNumericId(props.scopeType, props.scopeId)
    if (seq !== requestSeq) return
    const res = await getAlbums(props.scopeType, id)
    if (seq !== requestSeq) return
    albums.value = res.data ?? []
  } catch (e) {
    if (seq !== requestSeq) return
    // 通常の 403・404 は ScopeNotFound に寄せる（FE 規約。機能閉鎖 FEATURE_GATE_001 は対象外で、再試行を出す）
    if (markIfDenied(e)) return
    loadFailed.value = true
    loadError.value = e
  } finally {
    if (seq === requestSeq) loading.value = false
  }
}

function openVideoPlayer(photo: GalleryPhoto) {
  selectedVideo.value = photo
  videoDialogVisible.value = true
}

watch(() => [props.scopeType, props.scopeId], () => loadAlbums())
onMounted(() => loadAlbums())
defineExpose({ refresh: loadAlbums, openVideoPlayer })
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <h2 class="text-lg font-semibold">{{ $t('gallery.title') }}</h2>
      <Button :label="$t('gallery.createAlbum')" icon="pi pi-plus" @click="emit('create')" />
    </div>

    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <!-- 403（権限拒否・機能の閉鎖）でも再試行できるよう showRetry を明示する -->
    <DashboardErrorState
      v-else-if="loadFailed"
      :error="loadError"
      :show-retry="true"
      testid="gallery-load-error"
      @retry="loadAlbums"
    />

    <div v-else class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
      <button
        v-for="album in albums"
        :key="album.id"
        class="overflow-hidden rounded-xl border border-surface-300 bg-surface-0 text-left transition-shadow hover:shadow-md"
        @click="emit('select', album)"
      >
        <div class="aspect-video bg-surface-100">
          <!-- 表紙は coverPhotoId のみで画像 URL を解決できないため、代替アイコンを出す -->
          <div class="flex h-full items-center justify-center">
            <i class="pi pi-images text-3xl text-surface-300" />
          </div>
        </div>
        <div class="p-3">
          <h3 class="text-sm font-semibold">{{ album.title }}</h3>
          <p class="text-xs text-surface-400">{{ album.photoCount ?? 0 }}{{ $t('gallery.photoCount') }}</p>
        </div>
      </button>
    </div>

    <div v-if="!loading && !loadFailed && albums.length === 0" class="py-12 text-center">
      <i class="pi pi-images mb-3 text-4xl text-surface-300" />
      <p class="text-surface-400">{{ $t('gallery.empty') }}</p>
    </div>

    <!-- 動画プレーヤーダイアログ -->
    <Dialog
      v-model:visible="videoDialogVisible"
      modal
      :header="$t('gallery.videoPlay')"
      :style="{ width: '90vw', maxWidth: '800px' }"
      :draggable="false"
    >
      <div v-if="selectedVideo">
        <!-- 処理中 -->
        <div
          v-if="selectedVideo.processingStatus === 'PENDING' || selectedVideo.processingStatus === 'PROCESSING'"
          class="flex h-48 items-center justify-center"
        >
          <div class="text-center">
            <i class="pi pi-spin pi-spinner text-2xl" />
            <p class="mt-2 text-sm">{{ $t('gallery.videoProcessing') }}</p>
          </div>
        </div>
        <!-- 失敗 -->
        <div
          v-else-if="selectedVideo.processingStatus === 'FAILED'"
          class="flex h-48 items-center justify-center bg-surface-100"
        >
          <div class="text-center text-surface-400">
            <i class="pi pi-video text-2xl" />
            <p class="mt-2 text-sm">{{ $t('gallery.videoFailed') }}</p>
          </div>
        </div>
        <!-- 再生可能 -->
        <VideoPlayer
          v-else
          :file-key="selectedVideo.r2Key"
          :thumbnail-url="selectedVideo.thumbnailUrl ?? undefined"
          :mime-type="selectedVideo.contentType"
        />
      </div>
    </Dialog>
  </div>
</template>
