import {t} from './i18n.mjs';
import {viewId} from './views.mjs';

export function bindSceneViews({request, url, snapshot, restore, ready}) {
  const panel = document.getElementById('scene-bookmarks');
  const list = document.getElementById('camera-list'), form = document.getElementById('camera-create');
  const name = document.getElementById('camera-name'), status = document.getElementById('camera-status');
  const apply = document.getElementById('camera-restore'), update = document.getElementById('camera-update');
  const remove = document.getElementById('camera-delete');
  let rows = [], busy = false;

  function controls() {
    const selected = rows.some(row => row.id === list.value);
    list.disabled = busy || !rows.length;
    form.querySelector('button').disabled = busy || !ready();
    apply.disabled = update.disabled = busy || !selected || !ready();
    remove.disabled = busy || !selected;
  }
  async function read(selected) {
    ({views:rows} = await (await request(url())).json());
    list.replaceChildren(...rows.map(({id,view}) => new Option(view.name,id)));
    if (!rows.length) list.add(new Option(t('No saved views'), ''));
    if (rows.some(row => row.id === selected)) list.value = selected;
  }
  async function perform(action) {
    if (busy) return;
    busy = true;
    controls();
    status.textContent = '';
    try { await action(); }
    catch (error) {
      status.textContent = error.message;
      try { await read(list.value); } catch { /* Reopening retries loading. */ }
    } finally { busy = false; controls(); }
  }
  function save(row, view) {
    const id = row?.id ?? viewId();
    return perform(async () => {
      await request(url(), {id, expectedVersion:row?.version ?? 0, view});
      await read(id);
      if (!row) name.value = '';
      status.textContent = view ? t('Saved.') : t('Deleted.');
    });
  }
  panel.ontoggle = () => { if (panel.open) void perform(() => read(list.value)); };
  list.onchange = controls;
  form.onsubmit = event => {
    event.preventDefault();
    if (name.value.trim()) void save(null, {name:name.value.trim(), ...snapshot()});
  };
  const selected = () => rows.find(row => row.id === list.value);
  update.onclick = () => { const row = selected(); if (row) void save(row, {...snapshot(), name:row.view.name}); };
  remove.onclick = () => {
    const row = selected();
    if (row && window.confirm(t('Delete {name}?', {name: row.view.name}))) void save(row, null);
  };
  apply.onclick = () => void perform(async () => {
    const row = selected();
    if (row) { await restore(row.view); panel.open = false; }
  });
  controls();
  return controls;
}
