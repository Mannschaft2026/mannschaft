<script setup lang="ts">
/**
 * LP（公開の紹介面）で、先行リリースの範囲外機能に付ける「工事中」の札（A4-5 T10。CMP-261201-2347）。
 *
 * 札を付けた項目は押せない（`<div aria-disabled="true">` 等で描き、`a[href]`・`button` にしない）。
 * 対象の棚卸し表は `~/utils/lpUnderConstruction`、出すかどうかは `useExtendedScopeOpen()` で呼び出し側が決める。
 * アプリ内の画面ではこの札を使わない（範囲外は従来どおり隠す）。
 */
const { t } = useI18n()
</script>

<template>
  <span
    data-testid="under-construction-badge"
    class="inline-flex max-w-full items-center gap-1 rounded-lg bg-amber-100 px-2 py-0.5 align-middle text-[0.7rem] font-semibold leading-tight text-amber-800 dark:bg-amber-900/40 dark:text-amber-200"
  >
    <i class="pi pi-wrench shrink-0 text-[0.6rem]" aria-hidden="true" />
    <!-- 狭いカード（スマホの 2 列タイル等）では札の文言も折り返してはみ出さない（FE 規約 §3b） -->
    <span class="min-w-0 break-words">{{ t('landing.under_construction.badge') }}</span>
  </span>
</template>
