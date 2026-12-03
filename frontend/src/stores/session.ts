import { computed, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import { ApiError, request } from '../http'
import type { Session, User } from '../models'

const storageKey = 'campusfood.session'

function restore() {
  try {
    const value = JSON.parse(sessionStorage.getItem(storageKey) || 'null') as Session | null
    return value?.accessToken && Date.parse(value.expiresAt) > Date.now() ? value : null
  } catch {
    return null
  }
}

export const useSessionStore = defineStore('session', () => {
  const session = shallowRef(restore())
  const user = computed(() => session.value?.user)
  const token = computed(() => session.value?.accessToken)
  const staff = computed(() => user.value?.role === 'ADMIN' || user.value?.role === 'STAFF')
  let verifiedToken: string | undefined
  let verification: { token: string; result: Promise<boolean> } | undefined

  function save(value: Session | null) {
    session.value = value
    try {
      if (value) sessionStorage.setItem(storageKey, JSON.stringify(value))
      else sessionStorage.removeItem(storageKey)
    } catch {
      // 禁用会话存储的浏览器仍可在当前页面内正常登录。
    }
  }

  function clear() {
    verifiedToken = undefined
    save(null)
  }

  async function authenticate(username: string, password: string, portal: 'USER' | 'ADMIN', displayName?: string) {
    const registering = displayName !== undefined
    const value = await request<Session>(registering ? '/auth/register' : '/auth/login', {
      method: 'POST', anonymous: true,
      data: registering ? { username, password, displayName } : { username, password, portal },
    })
    verifiedToken = value.accessToken
    save(value)
  }

  async function verify() {
    const current = session.value
    if (!current || Date.parse(current.expiresAt) <= Date.now()) {
      clear()
      return false
    }
    if (verifiedToken === current.accessToken) return true
    if (verification?.token === current.accessToken) return verification.result
    const result = request<User>('/auth/me').then(profile => {
      if (session.value?.accessToken !== current.accessToken) return false
      verifiedToken = current.accessToken
      save({ ...current, user: profile })
      return true
    }).catch(error => {
      if (error instanceof ApiError && error.status === 401 && session.value?.accessToken === current.accessToken) clear()
      return false
    }).finally(() => {
      if (verification?.token === current.accessToken) verification = undefined
    })
    verification = { token: current.accessToken, result }
    return result
  }

  async function rename(displayName: string) {
    const current = session.value
    const profile = await request<User>('/auth/me', { method: 'PATCH', data: { displayName } })
    if (current && token.value === current.accessToken) save({ ...current, user: profile })
  }

  async function logout() {
    const accessToken = token.value
    try {
      await request<null>('/auth/logout', { method: 'POST' })
    } finally {
      if (accessToken === token.value) clear()
    }
  }

  return { user, token, staff, clear, authenticate, verify, rename, logout }
})
