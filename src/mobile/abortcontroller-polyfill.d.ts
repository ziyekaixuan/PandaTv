declare module 'abortcontroller-polyfill/dist/abortcontroller' {
  export const AbortController: typeof globalThis.AbortController
  export const AbortSignal: typeof globalThis.AbortSignal
}
