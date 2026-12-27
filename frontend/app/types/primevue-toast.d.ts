/**
 * PrimeVue の {@code ToastMessageOptions} は任意プロパティを実行時に保持して
 * {@code #message} スロットへ渡すが、型定義には {@code data} フィールドが無いため
 * ここで型拡張して結線する（{@code any} は使わず {@code unknown} で受ける）。
 * 利用側: app/composables/useUndoToast.ts、app/components/AppToastMessage.vue。
 *
 * declare module は .d.ts に置く（CMP-261224-2242）。型検査は分割して別プロセスで流すため、
 * .ts の中の型拡張は同じ分割にしか効かない。.d.ts は全分割に入る。
 */
declare module 'primevue/toast' {
  interface ToastMessageOptions {
    /** カスタムペイロード（Undo Toast では {@link UndoToastData}）。#message スロットで参照する */
    data?: unknown
  }
}

// モジュールにして、上の declare module を置き換えでなく拡張として扱わせる
export {}
