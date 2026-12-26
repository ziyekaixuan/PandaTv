export type DataErrorCode =
  | 'INVALID_INPUT'
  | 'NOT_FOUND'
  | 'NETWORK'
  | 'TIMEOUT'
  | 'RATE_LIMITED'
  | 'UPSTREAM'
  | 'INVALID_RESPONSE'
  | 'UNAVAILABLE'
  | 'STORAGE'

export class DataError extends Error {
  constructor(
    public readonly code: DataErrorCode,
    message: string,
    public readonly retryable = false,
    public readonly status?: number,
  ) {
    super(message)
    this.name = 'DataError'
  }
}

export interface DataWarning {
  code: DataErrorCode | 'CACHED' | 'PARTIAL'
  operation: string
  message: string
  at: number
}
