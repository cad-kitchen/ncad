import {t} from './i18n.mjs';
import {setStatus} from './loading.mjs';

const byId = id => document.getElementById(id);

function applyStyle(cell, style) {
  if (style['font-family'] !== undefined) cell.style.fontFamily = style['font-family'];
  if (style['font-size-mm'] !== undefined) cell.style.fontSize = style['font-size-mm'] + 'mm';
  if (style['padding-mm'] !== undefined) cell.style.padding = style['padding-mm'] + 'mm';
  if (style['bold?'] !== undefined) cell.style.fontWeight = style['bold?'] ? 'bold' : 'normal';
  if (style['wrap?'] !== undefined) cell.style.whiteSpace = style['wrap?'] ? 'pre-wrap' : 'pre';
  if (style.align) cell.style.textAlign = style.align;
  if (style.valign) cell.style.verticalAlign = style.valign;
}

export function createSpecificationsPanel(onSelect, canSelect) {
  const results = byId('specification-tables');
  const picker = byId('specification-picker'), select = byId('specification-select');
  const status = byId('specification-status'), error = byId('specification-error');
  let projectId, buildId, revision, names, selectedName, selectedRow, requestKey, timer, pending;

  function selectRow(row, notify = true) {
    if (row === selectedRow) return;
    if (selectedRow) {
      selectedRow.classList.remove('is-selected');
      selectedRow.querySelector('button').setAttribute('aria-pressed', 'false');
    }
    selectedRow = row;
    const control = row?.querySelector('button');
    if (control) {
      row.classList.add('is-selected');
      control.setAttribute('aria-pressed', 'true');
    }
    if (notify) onSelect(control ? JSON.parse(row.dataset.targets) : null);
  }

  const key = () => JSON.stringify([projectId, buildId, revision, selectedName]);

  function refresh() {
    const next = buildId && revision != null ? key() : null;
    if (next === requestKey) return;
    requestKey = next;
    clearTimeout(timer);
    pending?.abort();
    pending = undefined;
    selectRow(undefined);
    results.replaceChildren();
    results.removeAttribute('aria-busy');
    error.hidden = true;
    picker.hidden = !next || !names?.length;
    setStatus(status, '');
    if (!next) return;
    const controller = new AbortController();
    pending = controller;
    const {signal} = controller;
    results.setAttribute('aria-busy', 'true');
    setStatus(status, t('Calculating revision {revision}…', {revision}), true);
    timer = setTimeout(async () => {
      try {
        picker.hidden = !names?.length;
        if (!selectedName) {
          setStatus(status, t('There is no data for specifications yet.'));
          return;
        }
        const response = await fetch('/ui/projects/' + projectId + '/specifications', {
          method:'POST', headers:{'Content-Type':'application/json'}, signal,
          body:JSON.stringify({buildId, revision, name:selectedName})
        });
        if (!response.ok) {
          const data = await response.json();
          throw Error(data.error?.message || t('Could not calculate the specifications.'));
        }
        const html = await response.text();
        if (signal.aborted) return;
        const template = document.createElement('template');
        template.innerHTML = html;
        const sheet = template.content.firstElementChild;
        if (sheet.dataset.build !== buildId || Number(sheet.dataset.revision) !== revision) {
          throw Error(t('The build has changed.'));
        }
        for (const cell of sheet.querySelectorAll('[data-cell-style]')) {
          applyStyle(cell, JSON.parse(cell.dataset.cellStyle));
        }
        results.replaceChildren(sheet);
        setStatus(status, '');
      } catch (problem) {
        if (signal.aborted) return;
        error.textContent = problem.message;
        error.hidden = false;
        setStatus(status, '');
      } finally {
        if (pending === controller) {
          pending = undefined;
          results.removeAttribute('aria-busy');
        }
      }
    }, 60);
  }

  select.addEventListener('change', () => { selectedName = select.value; refresh(); });
  results.addEventListener('click', event => {
    const row = event.target.closest('tr.selectable-row');
    if (row && canSelect()) selectRow(row === selectedRow ? undefined : row);
  });
  results.addEventListener('keydown', event => {
    if (event.key === 'Escape') selectRow(undefined);
  });
  return {
    clearSelection() { selectRow(undefined, false); },
    update(project, active, requestedRevision) {
      const available = project.build?.capabilities?.specifications;
      if (project.projectId !== projectId || project.build?.buildId !== buildId || (!names && available)) {
        names = available;
        selectedName = names?.[0];
        select.replaceChildren(...(names ?? []).map(name => new Option(name, name)));
      }
      projectId = project.projectId;
      buildId = project.build?.buildId;
      revision = active ? requestedRevision : null;
      refresh();
      if (active && !buildId) setStatus(status, t('Attach a repository to the project.'));
    }
  };
}
