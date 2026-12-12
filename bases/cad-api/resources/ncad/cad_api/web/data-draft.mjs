import {t} from './i18n.mjs';
import {setStatus} from './loading.mjs';

function openDrafts() {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open('ncad-data-editor', 1);
    req.onupgradeneeded = () => req.result.createObjectStore('drafts');
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

async function access(db, mode, action) {
  const tx = (await db).transaction('drafts', mode);
  const req = action(tx.objectStore('drafts'));
  return new Promise((resolve, reject) => {
    tx.oncomplete = () => resolve(req.result);
    tx.onabort = tx.onerror = () => reject(tx.error ?? req.error);
  });
}

export function mountDataEditor({projectId, url, request, showError}) {
  const el = id => document.getElementById(id);
  const form = el('tree-form'), source = el('tree-source'), status = el('tree-revision');
  const reload = el('load-latest-tree'), restore = el('restore-tree-draft'), save = el('save-tree');
  let db, editor, latest, base, draft, backup, editing = false, writing = false, loading = false;
  let announced = -1, visible = false, storageFailed = false, flush, queued;
  let readDraft = true;
  function paint() {
    const conflict = editing && base < announced;
    save.disabled = writing || loading || !editing || conflict;
    reload.hidden = !conflict;
    reload.disabled = restore.disabled = writing || loading;
    restore.hidden = !backup || editing;
    source.inert = writing || loading;
    const message = writing ? t('Saving…') : loading ? t('Loading data…')
      : conflict ? t('Draft based on revision {base}. Current revision: {current}.', {base, current:announced})
      : base != null ? t('Revision {revision}', {revision:base}) : '';
    setStatus(status, message, writing || loading);
  }
  function persist(value) {
    queued = value ?? null;
    if (!flush) flush = drain();
    return flush;
  }
  async function drain() {
    // At most one IndexedDB write and one newer text are retained while typing.
    while (queued !== undefined) {
      const value = queued;
      queued = undefined;
      try {
        await access(db, 'readwrite', store => value ? store.put(value, projectId) : store.delete(projectId));
        storageFailed = false;
      } catch {
        storageFailed = true;
        showError('tree-error', t('Browser storage is unavailable. Keep this page open until you save.'));
      }
    }
    flush = undefined;
  }
  function showDocument(value, local) {
    latest = value;
    announced = Math.max(announced, value.revision);
    editing = Boolean(local && local.source !== value.source);
    draft = editing ? local.source : value.source;
    base = editing ? local.revision : value.revision;
    editor?.replaceSource(draft);
  }
  async function load(showLatest = false) {
    if (loading || writing || !visible || (!showLatest && (editing || latest?.revision >= announced))) return;
    const requested = announced;
    loading = true;
    paint();
    try {
      if (!db) db = openDrafts();
      const [response, {mountEditor}, saved] = await Promise.all([
        request(url), import('./editor.mjs'),
        readDraft ? access(db, 'readonly', store => store.get(projectId)).catch(() => undefined) : undefined
      ]);
      const value = await response.json();
      readDraft = false;
      if (showLatest && editing) {
        backup = {revision:base, source:draft};
        void persist(backup);
      }
      showDocument(value, showLatest ? undefined : saved);
      if (!editor) {
        editor = mountEditor(source, draft, {label:t('Project tree in EDN'), editable:true, sections:true,
          onChange(text) {
            draft = text;
            editing = draft !== latest.source;
            if (!editing) base = latest.revision;
            if (editing) backup = undefined;
            void persist(editing ? {revision:base, source:draft} : backup);
            paint();
          }});
        el('collapse-tree').disabled = el('expand-tree').disabled = false;
      }
      showError('tree-error');
    } catch (error) { showError('tree-error', error.message); }
    finally {
      loading = false;
      paint();
      if (announced > requested && latest && latest.revision < announced) void load();
    }
  }
  reload.onclick = () => void load(true);
  restore.onclick = () => {
    if (!backup || !latest) return;
    // The user explicitly chose to apply this text on top of the revision just inspected.
    const local = {...backup, revision:latest.revision};
    backup = undefined;
    showDocument(latest, local);
    void persist(editing ? local : null);
    paint();
  };
  el('collapse-tree').onclick = () => editor?.collapseSections();
  el('expand-tree').onclick = () => editor?.expandAll();
  form.onsubmit = async e => {
    e.preventDefault();
    if (save.disabled) return;
    writing = true;
    paint();
    showError('tree-error');
    try {
      const response = await request(url, {source:draft, revision:base});
      showDocument(await response.json());
      backup = undefined;
      await persist(null);
    } catch (error) {
      if (error.code === 'revision-conflict') {
        // The stream may still be catching up with the server.
        announced = Math.max(announced, base + 1);
      }
      showError('tree-error', error.message);
    } finally {
      writing = false;
      paint();
      if (!editing && latest.revision < announced) void load();
    }
  };
  const unsaved = () => Boolean(writing || flush || ((editing || backup) && storageFailed));
  window.addEventListener('beforeunload', e => {
    if (unsaved()) { e.preventDefault(); e.returnValue = ''; }
  });
  return {unsaved, update(revision, active) {
    announced = Math.max(announced, revision);
    visible = active;
    paint();
    void load();
  }};
}
