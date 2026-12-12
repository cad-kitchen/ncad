import {locale, t} from './i18n.mjs';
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

async function savedDrafts(db, projectId) {
  const [drafts, legacy] = await Promise.all([
    access(db, 'readonly', store => store.getAll(IDBKeyRange.bound([projectId, ''], [projectId, '\uffff']))),
    access(db, 'readonly', store => store.get(projectId))
  ]);
  if (legacy) drafts.push(legacy);
  return drafts.sort((a, b) => (b.savedAt ?? 0) - (a.savedAt ?? 0));
}

function discardRecoveredDraft(db, projectId, saved) {
  const key = saved.draftId ? [projectId, saved.draftId] : projectId;
  return access(db, 'readwrite', store => {
    const req = store.get(key);
    req.onsuccess = () => {
      const current = req.result;
      if (current && current.savedAt === saved.savedAt &&
          current.revision === saved.revision && current.source === saved.source) {
        store.delete(key);
      }
    };
    return req;
  });
}

const draftDate = new Intl.DateTimeFormat(locale, {dateStyle:'short', timeStyle:'medium'});
const draftKey = projectId => [projectId, crypto.getRandomValues(new Uint32Array(4)).join('-')];

export function mountDataEditor({projectId, url, request, showError, loadEditor = () => import('./editor.mjs')}) {
  const doc = document;
  const el = id => doc.getElementById(id);
  const form = el('tree-form'), source = el('tree-source'), status = el('tree-revision');
  const reload = el('load-latest-tree'), restore = el('restore-tree-draft'), save = el('save-tree');
  const picker = el('saved-tree-drafts');
  let key = draftKey(projectId);
  let db, editor, latest, base, draft, backup, editing = false, writing = false, loading = false;
  let announced = -1, visible = false, storageFailed = false, flush, queued;
  let readDraft = true, recovered;
  let candidates = [];
  function paint() {
    const conflict = editing && base < announced;
    save.disabled = writing || loading || !editing || conflict;
    reload.hidden = !conflict;
    reload.disabled = restore.disabled = writing || loading;
    restore.hidden = !backup || editing;
    picker.hidden = candidates.length === 0 || (editing && candidates.length === 1);
    picker.disabled = writing || loading;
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
        await access(db, 'readwrite', store => value
          ? store.put({revision:value.revision, source:value.source, draftId:key[1], savedAt:Date.now()}, key) : store.delete(key));
        storageFailed = false;
      } catch {
        storageFailed = true;
        showError('tree-error', t('Browser storage is unavailable. Keep this page open until you save.'));
      }
    }
    flush = undefined;
  }
  function showDocument(value, local, recovery = local) {
    latest = value;
    announced = Math.max(announced, value.revision);
    editing = Boolean(local && local.source !== value.source);
    recovered = editing ? recovery : undefined;
    draft = editing ? local.source : value.source;
    base = editing ? local.revision : value.revision;
    editor?.replaceSource(draft);
  }
  function showDraftChoices(drafts, current) {
    candidates = drafts.filter(saved => saved.source !== current.source);
    const option = (label, value) => Object.assign(doc.createElement('option'), {textContent:label, value});
    picker.replaceChildren(option(t('Open a saved draft'), ''), ...candidates.map((saved, index) =>
      option(saved.savedAt
        ? t('Revision {revision} · {time}', {revision:saved.revision, time:draftDate.format(saved.savedAt)})
        : t('Revision {revision} · Recovered draft', saved), String(index))));
  }
  async function load(showLatest = false) {
    if (loading || writing || !visible || (!showLatest && (editing || latest?.revision >= announced))) return;
    const requested = announced;
    loading = true;
    paint();
    try {
      if (!db) db = openDrafts();
      const [response, {mountEditor}, saved] = await Promise.all([
        request(url), loadEditor(),
        readDraft || showLatest ? savedDrafts(db, projectId).catch(() => []) : undefined
      ]);
      const value = await response.json();
      readDraft = false;
      if (showLatest && editing) {
        backup = {revision:base, source:draft, recovered};
        void persist(backup);
      }
      if (saved) showDraftChoices(saved, value);
      showDocument(value, saved && !showLatest ? candidates[0] : undefined);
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
  picker.onchange = async () => {
    const saved = candidates[picker.value];
    picker.value = '';
    if (!saved || writing || loading) return;
    writing = true;
    paint();
    try {
      if (editing) await persist({revision:base, source:draft});
      else if (flush) await flush;
      if (storageFailed) return;
      key = draftKey(projectId);
      showDocument(latest, saved);
    } finally {
      writing = false;
      paint();
    }
  };
  restore.onclick = () => {
    if (!backup || !latest) return;
    // The user explicitly chose to apply this text on top of the revision just inspected.
    const local = {...backup, revision:latest.revision};
    backup = undefined;
    showDocument(latest, local, local.recovered);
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
      const submitted = draft, saved = recovered;
      const value = await (await request(url, {source:submitted, revision:base})).json();
      if (draft === submitted) {
        showDocument(value);
        showDraftChoices(candidates.filter(saved => saved.source !== submitted), value);
        backup = undefined;
        await persist(null);
        if (saved?.source === submitted) {
          // A different tab may have saved a newer version while this draft was open.
          await discardRecoveredDraft(db, projectId, saved).catch(() => {});
        }
      } else {
        latest = value;
        announced = Math.max(announced, value.revision);
      }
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
