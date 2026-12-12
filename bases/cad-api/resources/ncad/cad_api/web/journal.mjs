import {locale, t} from './i18n.mjs';

const formatDate = new Intl.DateTimeFormat(locale, {
  day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'
});

async function copyCommandSource(source) {
  if (navigator.clipboard) {
    try {
      await navigator.clipboard.writeText(source);
      return true;
    } catch { /* Try the selection-based fallback on browsers that deny clipboard access. */ }
  }
  // The home dashboard can run over LAN HTTP, where the Clipboard API is unavailable.
  const focused = document.activeElement;
  const input = document.createElement('textarea');
  input.className = 'command-clipboard';
  input.value = source;
  input.readOnly = true;
  input.addEventListener('copy', event => {
    if (!event.clipboardData) return;
    event.clipboardData.setData('text/plain', source);
    event.preventDefault();
  }, {once: true});
  document.body.append(input);
  try {
    input.focus({preventScroll: true});
    input.select();
    return document.execCommand('copy');
  } catch {
    return false;
  } finally {
    input.remove();
    focused?.focus({preventScroll: true});
  }
}

function localizeTimes(root) {
  for (const time of root.querySelectorAll('time')) time.textContent = formatDate.format(new Date(time.dateTime));
}

export function mountJournal(projectId, request, showError) {
  const list = document.getElementById('command-list');
  const older = document.getElementById('older-commands');
  let before = list.firstElementChild.dataset.before;
  let latest = Number(list.querySelector('.command-row')?.dataset.position || 0);
  let target = latest, fetching = false;
  localizeTimes(list);

  async function read(query) {
    const response = await request('/ui/projects/' + projectId + '/journal?' + query);
    const template = document.createElement('template');
    template.innerHTML = await response.text();
    const page = template.content.firstElementChild;
    localizeTimes(page);
    return page;
  }

  older.onclick = async () => {
    older.disabled = true;
    showError('history-error');
    try {
      const page = await read('before=' + before);
      before = page.dataset.before;
      list.append(page);
      older.hidden = !before;
    } catch (error) { showError('history-error', error.message); }
    finally { older.disabled = false; }
  };

  async function update(position) {
    target = Math.max(target, position);
    if (fetching || latest >= target) return;
    fetching = true;
    showError('history-error');
    try {
      while (latest < target) {
        const page = await read('after=' + latest);
        const first = Number(page.querySelector('.command-row')?.dataset.position);
        if (!(first > latest)) break;
        latest = first;
        list.prepend(page);
        document.getElementById('journal-empty').hidden = true;
      }
    } catch (error) { showError('history-error', error.message); }
    finally { fetching = false; }
  }

  const editors = new WeakMap();
  list.addEventListener('toggle', async event => {
    const row = event.target.closest('.command-row');
    const details = row?.querySelector('.command-function');
    if (!details) return;
    const container = details.querySelector('.command-source-code');
    const preview = container.querySelector('pre');
    if (!row.open || !details.open) {
      editors.get(row)?.destroy();
      editors.delete(row);
      preview.hidden = false;
      return;
    }
    try {
      const {formatCommandSource, mountEditor} = await import('./editor.mjs');
      if (!row.open || !details.open || editors.has(row)) return;
      const view = mountEditor(container, formatCommandSource(preview.textContent), {label:t('Function'), wrap:true});
      editors.set(row, view);
      preview.hidden = true;
    } catch { /* Keep the original text readable if the editor cannot load. */ }
  }, true);
  list.addEventListener('click', async event => {
    const button = event.target.closest('.command-function-tools button');
    if (!button) return;
    const source = button.closest('.command-function').querySelector('pre').textContent;
    button.nextElementSibling.textContent = await copyCommandSource(source) ? t('Copied') : t('Could not copy.');
  });
  return {update};
}
