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
  <!-- 他セクションと同じ「小見出し → 見出し → 説明 → 本文」の形。本文は中央そろえの流れ図＋要点＋導線 -->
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

      <!-- 「ブラウザで開いたページ」→「＋ ホーム画面に追加」→「ホーム画面のアプリ」を1本の流れで見せる。
           想いセクションと同じ「緑の丸を線でつなぐ」表現にそろえ、絵を枠で囲まない -->
      <div
        aria-hidden="true"
        class="flex flex-col items-center justify-center gap-3 sm:flex-row sm:gap-0"
      >
        <!-- ブラウザで開いたページ -->
        <div class="w-44 overflow-hidden rounded-xl bg-white shadow-sm ring-1 ring-surface-200 dark:bg-surface-800 dark:ring-surface-700">
          <div class="flex items-center gap-1 bg-surface-100 px-2 py-1.5 dark:bg-surface-700">
            <span class="h-1.5 w-1.5 rounded-full bg-surface-300 dark:bg-surface-500" />
            <span class="h-1.5 w-1.5 rounded-full bg-surface-300 dark:bg-surface-500" />
            <span class="h-1.5 w-1.5 rounded-full bg-surface-300 dark:bg-surface-500" />
            <span class="ml-1.5 h-2.5 flex-1 rounded-full bg-white dark:bg-surface-600" />
          </div>
          <div class="flex items-center gap-2 p-3">
            <span class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary text-xs font-black text-white">M</span>
            <span class="flex flex-1 flex-col gap-1.5">
              <span class="h-1.5 w-full rounded-full bg-surface-200 dark:bg-surface-600" />
              <span class="h-1.5 w-2/3 rounded-full bg-surface-200 dark:bg-surface-600" />
            </span>
          </div>
          <div class="grid grid-cols-3 gap-1.5 px-3 pb-3">
            <span v-for="n in 3" :key="n" class="h-6 rounded-md bg-primary/10" />
          </div>
        </div>

        <!-- ＋ ホーム画面に追加（線でつなぐ） -->
        <div class="flex flex-col items-center sm:flex-row">
          <span class="h-5 w-0.5 bg-gradient-to-b from-primary/20 to-primary sm:h-0.5 sm:w-10 sm:bg-gradient-to-r" />
          <span class="flex flex-col items-center gap-1.5 sm:mt-6">
            <span
              class="flex h-10 w-10 items-center justify-center rounded-full border-2 border-primary bg-white text-primary shadow-sm dark:bg-surface-800"
            >
              <i class="pi pi-plus text-sm" />
            </span>
            <span class="text-xs font-medium text-surface-600 dark:text-surface-300">
              {{ t('landing.v2.pwa.button') }}
            </span>
          </span>
          <span class="h-5 w-0.5 bg-gradient-to-b from-primary to-primary/20 sm:h-0.5 sm:w-10 sm:bg-gradient-to-r" />
        </div>

        <!-- ホーム画面に並んだアプリ -->
        <div
          class="w-28 rounded-[1.5rem] border-4 border-surface-800 bg-gradient-to-b from-primary/20 to-primary/5 px-2 pb-1.5 pt-2 dark:border-surface-600"
        >
          <div class="mx-auto mb-2.5 h-1 w-8 rounded-full bg-surface-800/80 dark:bg-surface-600" />
          <div class="grid grid-cols-3 gap-1.5">
            <template v-for="n in 12" :key="n">
              <span
                v-if="n === 5"
                class="relative flex aspect-square w-full items-center justify-center rounded-md bg-primary text-[0.6rem] font-black text-white shadow-md ring-2 ring-primary/30"
              >
                M
                <span class="absolute -right-1 -top-1 h-2 w-2 rounded-full border border-white bg-red-500" />
              </span>
              <span
                v-else
                class="aspect-square w-full rounded-md"
                :class="n % 3 === 0 ? 'bg-white/90 dark:bg-surface-700' : 'bg-white/60 dark:bg-surface-700/60'"
              />
            </template>
          </div>
          <div class="mx-auto mt-2.5 h-1 w-8 rounded-full bg-surface-800/70 dark:bg-surface-500" />
        </div>
      </div>

      <!-- 要点と導線 -->
      <div class="mt-8 text-center">
        <!-- 狭い画面では、リスト全体を中央に置きつつ各行は左そろえ（中央そろえのまま折り返すと行頭がずれるため） -->
        <ul class="mx-auto flex w-fit max-w-full flex-col items-start gap-2 text-left md:w-auto md:flex-row md:flex-wrap md:justify-center md:gap-x-6">
          <li
            v-for="(point, i) in points"
            :key="i"
            class="flex items-start gap-1.5 text-sm text-surface-600 dark:text-surface-300"
          >
            <i class="pi pi-check-circle mt-0.5 shrink-0 text-primary" />
            <span>{{ point }}</span>
          </li>
        </ul>

          <!-- インストール済み: バッジのみ -->
          <p
            v-if="isInstalled"
            class="mt-8 inline-flex items-center gap-1.5 text-sm font-medium text-primary"
          >
            <i class="pi pi-check-circle" />
            {{ t('pwa.installed') }}
          </p>

          <!-- ネイティブプロンプト可能: 追加ボタン＋追加方法リンク -->
          <!-- 副ボタンは「想いを読む」と同じ「淡い緑の塗り＋細い線」にそろえる（主ボタン「ホーム画面に追加」は塗り） -->
          <div v-else-if="canInstall" class="mt-8 flex flex-wrap items-center justify-center gap-3">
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
          <div v-else class="mt-8">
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
    </div>

    <LpPwaGuideModal v-model:visible="guideVisible" />
  </section>
</template>
