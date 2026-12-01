// Errors already shown to the user, so the last-resort handlers do not show them again.
//
// Case (PR #56 review): a route guard throws → router.onError shows it, and router.push
// rejects with the same error. RouterLink catches that rejection, but el-menu's `router`
// mode does not, so it reaches `unhandledrejection` and would be shown a second time.

const handled = new WeakSet<object>()

export function markErrorHandled(err: unknown): void {
  if (typeof err === 'object' && err !== null) handled.add(err)
}

export function isErrorHandled(err: unknown): boolean {
  return typeof err === 'object' && err !== null && handled.has(err)
}
