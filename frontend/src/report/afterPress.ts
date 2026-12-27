// What the page does when the focus leaves a field may move the things below it. The focus leaves when the mouse
// button goes down, and a button that has moved away before it comes up again is not clicked (#593).
import { onBeforeUnmount, onMounted } from 'vue'

/** Runs `action` at once, or once the click is over when a mouse button is down. */
export function useAfterPress(action: () => void): () => void {
  let pressed = false
  let waiting = false
  let timer: ReturnType<typeof setTimeout> | undefined

  function onDown(): void {
    pressed = true
  }
  function onUp(): void {
    pressed = false
    if (!waiting) return
    waiting = false
    timer = setTimeout(action) // `click` comes right after `mouseup`
  }

  // Before anything on the page can stop them.
  onMounted(() => {
    window.addEventListener('mousedown', onDown, true)
    window.addEventListener('mouseup', onUp, true)
  })
  onBeforeUnmount(() => {
    window.removeEventListener('mousedown', onDown, true)
    window.removeEventListener('mouseup', onUp, true)
    clearTimeout(timer)
  })

  return () => {
    if (pressed) waiting = true
    else action()
  }
}
