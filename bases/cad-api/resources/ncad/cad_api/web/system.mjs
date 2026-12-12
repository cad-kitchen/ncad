export function mountDashboard() {
  const refresh = document.getElementById('refresh-status');
  const error = document.getElementById('status-error');
  let pending = false;
  async function update() {
    if (pending || document.hidden) return;
    pending = true;
    try {
      const response = await fetch('/ui/dashboard');
      if (!response.ok) throw Error();
      const page = new DOMParser().parseFromString(await response.text(), 'text/html');
      const metrics = page.getElementById('system-metrics');
      if (!metrics) throw Error();
      document.getElementById('system-metrics').replaceWith(metrics);
      error.hidden = true;
    } catch {
      error.hidden = false;
    } finally {
      pending = false;
    }
  }
  refresh.addEventListener('click', event => {
    if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button !== 0) return;
    event.preventDefault();
    update();
  });
  document.addEventListener('visibilitychange', update);
  setInterval(update, 15000);
}

export function mountApi() {
  const field = document.getElementById('api-search');
  const groups = [...document.querySelectorAll('.api-group')];
  function filter() {
    const terms = field.value.trim().toLowerCase().split(/\s+/);
    for (const group of groups) {
      const rows = [...group.querySelectorAll('details')];
      for (const row of rows) {
        const label = row.querySelector('summary').textContent.toLowerCase();
        row.hidden = !terms.every(term => label.includes(term));
      }
      group.hidden = rows.every(row => row.hidden);
    }
    document.getElementById('no-endpoints').hidden = groups.some(group => !group.hidden);
  }
  field.addEventListener('input', filter);
  function openAnchor() {
    const row = document.getElementById(location.hash.slice(1));
    if (row?.matches('.api-operation')) {
      field.value = '';
      filter();
      row.open = true;
      row.scrollIntoView({block: 'nearest'});
    }
  }
  window.addEventListener('hashchange', openAnchor);
  openAnchor();
}
