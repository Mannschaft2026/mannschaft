/** クライアントで実行中か。SSR を模す spec が差し替える。 */
export const isClientRuntime = (): boolean => import.meta.client === true
