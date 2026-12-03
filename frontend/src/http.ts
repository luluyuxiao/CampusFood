import axios, { type AxiosRequestConfig } from 'axios'

interface ApiResponse<T> {
  code: string
  message: string
  data: T
}

export class ApiError extends Error {
  constructor(message: string, public readonly code: string, public readonly status?: number) {
    super(message)
  }
}

const client = axios.create({ baseURL: '/api', timeout: 12_000 })
let readToken: () => string | undefined = () => undefined
let onSessionExpired: () => void = () => undefined

export function configureSession(getToken: typeof readToken, expire: typeof onSessionExpired) {
  readToken = getToken
  onSessionExpired = expire
}

export async function request<T>(
  url: string,
  config: AxiosRequestConfig & { anonymous?: boolean } = {},
): Promise<T> {
  const { anonymous, ...options } = config
  const token = anonymous ? undefined : readToken()
  try {
    const response = await client.request<ApiResponse<T>>({
      ...options,
      url,
      headers: { ...options.headers, ...(token && { Authorization: `Bearer ${token}` }) },
    })
    if (response.data?.code !== 'OK') {
      throw new ApiError(response.data?.message || '服务返回了无法识别的结果', response.data?.code || 'INVALID_RESPONSE')
    }
    return response.data.data
  } catch (error) {
    if (!axios.isAxiosError<ApiResponse<unknown>>(error) || axios.isCancel(error)) throw error
    const status = error.response?.status
    const payload = error.response?.data
    if (status === 401 && token && token === readToken()) onSessionExpired()
    const message = payload?.message || (status ? '服务暂时不可用，请稍后重试' : '连接服务失败，请检查网络后重试')
    throw new ApiError(message, payload?.code || 'REQUEST_FAILED', status)
  }
}

export function errorMessage(error: unknown) {
  return error instanceof ApiError ? error.message : '操作失败，请稍后重试'
}
