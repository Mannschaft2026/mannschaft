<script setup lang="ts">
/**
 * LP v2: PWA インストール導線セクション（他セクションと同じ見出し構成＋ホーム画面のミニUIモック）。
 *
 * 既存の F12.6 実装（usePWAInstall）を再利用しつつ、どの環境でも導線が出るようにする。
 * - canInstall（Chromium でネイティブプロンプト可）: 「ホーム画面に追加」で prompt() ＋「追加方法を見る」モーダル
 * - それ以外（PC Chrome/Edge の未発火・iOS 含む非 installed）: 「ホーム画面への追加方法」モーダル
 * - isInstalled（スタンドアロン起動中）: バッジのみ
 * → インストール済み以外は必ず何らかの導線が出る。
 */
import { usePWAInstall } from '~/composables/usePWAInstall'
import LpPwaGuideModal from '~/components/landing/v2/LpPwaGuideModal.vue'

const { t, tm, rt } = useI18n()
const { canInstall, isInstalled, promptInstall } = usePWAInstall()

const guideVisible = ref(false)
const installing = ref(false)

async function handleInstall() {
  installing.value = true
  try {
    await promptInstall()
  } finally {
    installing.value = false
  }
}

function openGuide() {
  guideVisible.value = true
}

// 配列ロケールは tm() + rt() で解決する（t() は文字列しか返せない）
const points = computed(() => {
  const raw: unknown = tm('landing.v2.pwa.points')
  if (Array.isArray(raw)) return raw.map((p) => rt(p as Parameters<typeof rt>[0]))
  return []
})
</script>

<template>
  <!-- 他セクションと同じ「小見出し → 見出し → 説明 → 本文」の形にそろえ、入り口と同じく左に説明・右に絵を置く -->
  <section id="lp-pwa" aria-labelledby="lp-pwa-heading" class="py-14 dark:bg-surface-900">
    <div class="mx-auto max-w-4xl px-4">
      <div class="mb-8 text-center">
        <LpSectionEyebrow :label="t('landing.v2.sections.pwa')" />
        <h2 id="lp-pwa-heading" class="text-2xl font-bold text-surface-900 dark:text-white md:text-3xl">
          <LpWrapText path="landing.v2.pwa.heading_segments" />
        </h2>
        <p class="mt-3 text-surface-500">
          <LpWrapText path="landing.v2.pwa.desc_segments" />
        </p>
      </div>

      <div class="grid items-center gap-8 md:grid-cols-2">
        <!-- 説明＋導線 -->
        <div>
          <ul class="space-y-2.5">
            <li
              v-for="(point, i) in points"
              :key="i"
              class="flex items-start gap-2.5 text-sm text-surface-600 dark:text-surface-300"
            >
              <i class="pi pi-check-circle mt-0.5 shrink-0 text-primary" />
              <span>{{ point }}</span>
            </li>
          </ul>

          <!-- インストール済み: バッジのみ -->
          <p
            v-if="isInstalled"
            class="mt-5 inline-flex items-center gap-1.5 text-sm font-medium text-primary"
          >
            <i class="pi pi-check-circle" />
            {{ t('pwa.installed') }}
          </p>

          <!-- ネイティブプロンプト可能: 追加ボタン＋追加方法リンク -->
          <!-- ボタンの見た目は「想いを読む」と同じ（副ボタン: secondary・outlined・rounded＋共通の太枠 field-bordered）にそろえる -->
          <div v-else-if="canInstall" class="mt-6 flex flex-wrap items-center gap-3">
            <Button
              :label="t('landing.v2.pwa.button')"
              icon="pi pi-plus"
              rounded
              :loading="installing"
              @click="handleInstall"
            />
            <Button
              :label="t('landing.v2.pwa.guide.guide_button')"
              icon="pi pi-mobile"
              severity="secondary"
              outlined
              rounded
              class="field-bordered"
              @click="openGuide"
            />
          </div>

          <!-- 未発火（PC Chrome/Edge・iOS 等）: 必ず「追加方法」モーダル導線を出す -->
          <div v-else class="mt-6">
            <Button
              :label="t('landing.v2.pwa.guide.guide_button')"
              icon="pi pi-mobile"
              severity="secondary"
              outlined
              rounded
              class="field-bordered"
              @click="openGuide"
            />
          </div>
        </div>

        <!-- CSSミニUIモック: ホーム画面に Mannschaft のアイコンが並んでいる様子（入り口セクションのモックと同じ枠） -->
        <div
          aria-hidden="true"
          class="rounded-2xl field-bordered bg-surface-50 p-3 shadow-sm dark:bg-surface-800"
        >
          <div class="mb-3 flex items-center gap-1.5 px-1">
            <span class="h-2.5 w-2.5 rounded-full bg-surface-300 dark:bg-surface-600" />
            <span class="h-2.5 w-2.5 rounded-full bg-surface-300 dark:bg-surface-600" />
            <span class="h-2.5 w-2.5 rounded-full bg-surface-300 dark:bg-surface-600" />
            <span class="ml-2 text-[0.65rem] font-medium text-surface-400">
              {{ t('landing.v2.pwa.mock_caption') }}
            </span>
          </div>

          <!-- スマホ本体 -->
          <div
            class="mx-auto w-44 rounded-[1.75rem] border-4 border-surface-800 bg-gradient-to-b from-primary/20 to-primary/5 px-3 pb-4 pt-2 dark:border-surface-600"
          >
            <div class="mx-auto mb-3 h-1.5 w-12 rounded-full bg-surface-800/80 dark:bg-surface-600" />
            <div class="grid grid-cols-4 gap-2.5">
              <template v-for="n in 12" :key="n">
                <!-- 6番目に Mannschaft のアイコン -->
                <div v-if="n === 6" class="flex flex-col items-center gap-0.5">
                  <div
                    class="relative flex aspect-square w-full items-center justify-center rounded-lg bg-primary text-xs font-black text-white shadow-md ring-2 ring-primary/30 ring-offset-1 ring-offset-transparent"
                  >
                    M
                    <span class="absolute -right-1 -top-1 h-2.5 w-2.5 rounded-full border-2 border-white bg-red-500" />
                  </div>
                </div>
                <div
                  v-else
                  class="aspect-square w-full rounded-lg"
                  :class="n % 3 === 0 ? 'bg-white/90 dark:bg-surface-700' : 'bg-white/60 dark:bg-surface-700/60'"
                />
              </template>
            </div>
            <!-- ドック -->
            <div class="mt-4 grid grid-cols-4 gap-2.5 rounded-xl bg-white/50 p-1.5 dark:bg-surface-700/50">
              <div v-for="n in 4" :key="n" class="aspect-square w-full rounded-lg bg-white/80 dark:bg-surface-600" />
            </div>
          </div>
        </div>
      </div>
    </div>

    <LpPwaGuideModal v-model:visible="guideVisible" />
  </section>
</template>
