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
  <section id="lp-pwa" aria-labelledby="lp-pwa-heading" class="scroll-mt-16 py-14 dark:bg-surface-900">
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
          <!-- 副ボタンは「想いを読む」と同じ「淡い緑の塗り・枠なし」にそろえる（主ボタン「ホーム画面に追加」は塗り） -->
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
              text
              rounded
              class="!border !border-primary/40 !bg-primary/10 font-semibold hover:!bg-primary/20"
              @click="openGuide"
            />
          </div>

          <!-- 未発火（PC Chrome/Edge・iOS 等）: 必ず「追加方法」モーダル導線を出す -->
          <div v-else class="mt-6">
            <Button
              :label="t('landing.v2.pwa.guide.guide_button')"
              icon="pi pi-mobile"
              text
              rounded
              class="!border !border-primary/40 !bg-primary/10 font-semibold hover:!bg-primary/20"
              @click="openGuide"
            />
          </div>
        </div>

        <!-- CSSミニUIモック: スマホのホーム画面に Mannschaft のアイコンが並んでいる様子。
             ブラウザ窓の飾り（3つの点）は付けない（窓の中にスマホがあると不自然なため）。枠は入り口セクションと同じ -->
        <div
          aria-hidden="true"
          class="flex flex-col items-center rounded-2xl field-bordered bg-surface-50 px-3 py-6 shadow-sm dark:bg-surface-800"
        >
          <!-- スマホ本体（縦長） -->
          <div
            class="w-40 rounded-[2rem] border-4 border-surface-800 bg-gradient-to-b from-primary/20 to-primary/5 px-3 pb-2 pt-2 dark:border-surface-600"
          >
            <!-- ステータスバー -->
            <div class="mb-4 flex items-center justify-between px-1">
              <span class="h-1.5 w-5 rounded-full bg-surface-800/70 dark:bg-surface-500" />
              <span class="h-1.5 w-10 rounded-full bg-surface-800/80 dark:bg-surface-600" />
              <span class="h-1.5 w-5 rounded-full bg-surface-800/70 dark:bg-surface-500" />
            </div>
            <div class="grid grid-cols-4 gap-2">
              <template v-for="n in 20" :key="n">
                <!-- 10番目に Mannschaft のアイコン -->
                <div
                  v-if="n === 10"
                  class="relative flex aspect-square w-full items-center justify-center rounded-lg bg-primary text-xs font-black text-white shadow-md ring-2 ring-primary/30 ring-offset-1 ring-offset-transparent"
                >
                  M
                  <span class="absolute -right-1 -top-1 h-2.5 w-2.5 rounded-full border-2 border-white bg-red-500" />
                </div>
                <div
                  v-else
                  class="aspect-square w-full rounded-lg"
                  :class="n % 3 === 0 ? 'bg-white/90 dark:bg-surface-700' : 'bg-white/60 dark:bg-surface-700/60'"
                />
              </template>
            </div>
            <!-- ドック -->
            <div class="mt-5 grid grid-cols-4 gap-2 rounded-xl bg-white/50 p-1.5 dark:bg-surface-700/50">
              <div v-for="n in 4" :key="n" class="aspect-square w-full rounded-lg bg-white/80 dark:bg-surface-600" />
            </div>
            <!-- ホームインジケーター -->
            <div class="mx-auto mt-2 h-1 w-12 rounded-full bg-surface-800/70 dark:bg-surface-500" />
          </div>
          <span class="mt-3 text-xs font-medium text-surface-400">
            {{ t('landing.v2.pwa.mock_caption') }}
          </span>
        </div>
      </div>
    </div>

    <LpPwaGuideModal v-model:visible="guideVisible" />
  </section>
</template>
