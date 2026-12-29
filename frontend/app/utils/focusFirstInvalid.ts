/** `data-invalid="true"` を付けた最初の欄の、操作できる部品へ焦点を移す（隠した file の input は対象外）。 */
export function focusFirstInvalid(root: HTMLElement | null | undefined): void {
  const target = root?.querySelector('[data-invalid="true"]')?.querySelector<HTMLElement>(
    'input:not([type="file"]):not([type="hidden"]), textarea, [role="combobox"], button',
  )
  target?.focus()
}
