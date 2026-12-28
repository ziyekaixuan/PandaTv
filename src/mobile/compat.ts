import { AbortController as LegacyController, AbortSignal as LegacySignal } from 'abortcontroller-polyfill/dist/abortcontroller'

// Vite lowers syntax, while dependencies still need missing WebView and Safari APIs.
export function installMobileCompat(): void {
  if (typeof Node !== 'undefined' && typeof Node.prototype.getRootNode !== 'function') {
    Object.defineProperty(Node.prototype, 'getRootNode', {
      configurable: true,
      writable: true,
      value: function getRootNode(this: Node): Node {
        let root = this
        while (root.parentNode) root = root.parentNode
        return root
      },
    })
  }

  if (typeof Object.hasOwn !== 'function') {
    Object.defineProperty(Object, 'hasOwn', {
      configurable: true,
      writable: true,
      value: (value: unknown, key: PropertyKey) => Object.prototype.hasOwnProperty.call(value, key),
    })
  }

  if (typeof Array.prototype.at !== 'function') {
    Object.defineProperty(Array.prototype, 'at', {
      configurable: true,
      writable: true,
      value: function at<T>(this: T[], index: number): T | undefined {
        const length = this.length >>> 0
        const relative = Math.trunc(index) || 0
        const target = relative >= 0 ? relative : length + relative
        return target < 0 || target >= length ? undefined : this[target]
      },
    })
  }

  if (typeof String.prototype.at !== 'function') {
    Object.defineProperty(String.prototype, 'at', {
      configurable: true,
      writable: true,
      value: function at(this: string, index: number): string | undefined {
        const text = String(this)
        const relative = Math.trunc(index) || 0
        const target = relative >= 0 ? relative : text.length + relative
        return target < 0 || target >= text.length ? undefined : text[target]
      },
    })
  }

  if (typeof Array.prototype.findLast !== 'function') {
    Object.defineProperty(Array.prototype, 'findLast', {
      configurable: true,
      writable: true,
      value: function findLast<T>(
        this: T[],
        predicate: (value: T, index: number, array: T[]) => unknown,
        thisArg?: unknown,
      ): T | undefined {
        for (let index = (this.length >>> 0) - 1; index >= 0; index--) {
          const value = this[index]
          if (predicate.call(thisArg, value, index, this)) return value
        }
        return undefined
      },
    })
  }

  if (typeof Array.prototype.findLastIndex !== 'function') {
    Object.defineProperty(Array.prototype, 'findLastIndex', {
      configurable: true,
      writable: true,
      value: function findLastIndex<T>(
        this: T[],
        predicate: (value: T, index: number, array: T[]) => unknown,
        thisArg?: unknown,
      ): number {
        for (let index = (this.length >>> 0) - 1; index >= 0; index--) {
          if (predicate.call(thisArg, this[index], index, this)) return index
        }
        return -1
      },
    })
  }

  const scope = globalThis as typeof globalThis & { __pandaAbortFetchPatched?: boolean }
  // Keep both constructors in the entry module. Older WebViews can start
  // the app without the separate DOM polyfill script having installed them.
  const needsController = typeof scope.AbortController !== 'function' || typeof scope.AbortSignal !== 'function'
  if (needsController) {
    scope.AbortController = LegacyController
    scope.AbortSignal = LegacySignal
  }
  if (typeof scope.AbortSignal.prototype.throwIfAborted !== 'function') {
    Object.defineProperty(scope.AbortSignal.prototype, 'throwIfAborted', {
      configurable: true,
      writable: true,
      value(this: AbortSignal) {
        if (this.aborted) throw this.reason ?? new DOMException('Aborted', 'AbortError')
      },
    })
  }
  const nativeRequest = typeof scope.Request === 'function' ? scope.Request : undefined
  if (
    typeof scope.fetch === 'function'
    && !scope.__pandaAbortFetchPatched
    && (needsController || !nativeRequest || !Object.prototype.hasOwnProperty.call(nativeRequest.prototype, 'signal'))
  ) {
    scope.__pandaAbortFetchPatched = true
    const nativeFetch = scope.fetch.bind(scope)
    const createAbortError = () => {
      try {
        return new DOMException('Aborted', 'AbortError')
      } catch {
        const error = new Error('Aborted')
        error.name = 'AbortError'
        return error
      }
    }
    scope.fetch = function abortableFetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
      const signal = init?.signal
      if (!signal) return nativeFetch(input, init)
      if (signal.aborted) return Promise.reject(createAbortError())
      const forwarded = { ...init }
      delete forwarded.signal
      let onAbort: (() => void) | undefined
      const cancelled = new Promise<never>((_, reject) => {
        onAbort = () => reject(createAbortError())
        signal.addEventListener('abort', onAbort, { once: true })
      })
      const cleanup = () => {
        if (onAbort) signal.removeEventListener('abort', onAbort)
      }
      const request = nativeFetch(input, forwarded)
      request.then(cleanup, cleanup)
      return Promise.race([cancelled, request])
    }
  }
}

installMobileCompat()
