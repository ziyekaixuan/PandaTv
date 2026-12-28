export function isPlayerRotated(element: Element): boolean {
  return window.matchMedia('(orientation: portrait)').matches &&
    Boolean(
      element.closest('.mobile-watch[data-rotate-player][data-fullscreen]') ||
      element.closest('.app[data-mobile][data-platform="android"][data-form-factor="phone"][data-fullscreen]'),
    )
}

export function playerPointerRatio(element: Element, clientX: number, clientY: number): number {
  const bounds = element.getBoundingClientRect()
  const rotated = isPlayerRotated(element)
  const width = rotated ? bounds.height : bounds.width
  // A clockwise quarter turn maps the player's horizontal axis to clientY.
  const offset = rotated ? clientY - bounds.top : clientX - bounds.left
  return width ? offset / width : 0
}
