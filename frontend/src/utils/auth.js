import { reactive } from 'vue'

export const authState = reactive({ checked: false, user: null })

export function setAuthUser(user) {
  authState.user = user
  authState.checked = true
}

export function clearAuthUser() {
  authState.user = null
  authState.checked = true
}

export function redirectToLogin() {
  if (window.location.pathname === '/login') return
  const cur = window.location.pathname + window.location.search + window.location.hash
  window.location.replace('/login?redirect=' + encodeURIComponent(cur))
}
