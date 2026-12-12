export function setStatus(element, message, loading = false) {
  element.textContent = message;
  element.classList.toggle('loading-status', loading);
}
