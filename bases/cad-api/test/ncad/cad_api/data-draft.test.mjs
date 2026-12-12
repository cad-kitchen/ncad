import assert from 'node:assert/strict';
import {test} from 'node:test';
import {setImmediate as settle} from 'node:timers/promises';
import {mountDataEditor} from '../../../resources/ncad/cad_api/web/data-draft.mjs';

function workspace(t, {normalize = source => source} = {}) {
  const originals = new Map(['document', 'window', 'indexedDB', 'IDBKeyRange'].map(key => [key, globalThis[key]]));
  t.after(() => {
    for (const [key, value] of originals) globalThis[key] = value;
  });
  const rows = new Map();
  const read = key => rows.get(JSON.stringify(key));
  const write = (value, key) => rows.set(JSON.stringify(key), structuredClone(value));
  const store = {
    get(key) {
      const req = {result: read(key)};
      queueMicrotask(() => req.onsuccess?.());
      return req;
    },
    getAll: ({projectId}) => ({result: [...rows].filter(([key]) => {
      const parsed = JSON.parse(key);
      return Array.isArray(parsed) && parsed[0] === projectId;
    }).map(([,value]) => structuredClone(value))}),
    put(value, key) { write(value, key); return {}; },
    delete(key) { rows.delete(JSON.stringify(key)); return {}; }
  };
  globalThis.IDBKeyRange = {bound: lower => ({projectId: lower[0]})};
  globalThis.indexedDB = {open() {
    const req = {result: {transaction() {
      const tx = {objectStore: () => store};
      queueMicrotask(() => queueMicrotask(() => tx.oncomplete()));
      return tx;
    }}};
    queueMicrotask(() => req.onsuccess());
    return req;
  }};
  globalThis.window = {addEventListener() {}};
  let server = {source:'{}', revision:0};

  async function tab(projectId = 'slab') {
    const elements = new Map();
    const el = id => {
      if (!elements.has(id)) elements.set(id, {classList:{toggle() {}}, replaceChildren() {}});
      return elements.get(id);
    };
    globalThis.document = {getElementById: el, createElement: () => ({})};
    const controller = mountDataEditor({
      projectId, url:'/tree',
      showError(_id, error) { if (error) assert.fail(error); },
      async request(_url, body) {
        if (body) server = {source:normalize(body.source), revision:server.revision + 1};
        return {json: async () => ({...server})};
      },
      async loadEditor() {
        return {mountEditor(parent, value, {onChange}) {
          parent.input = text => { parent.text = text; onChange(text); };
          parent.text = value;
          return {replaceSource(text) { parent.text = text; }};
        }};
      }
    });
    controller.update(server.revision, true);
    await settle();
    const source = el('tree-source');
    assert.equal(typeof source.input, 'function');
    return {el, source, controller, save: () => el('tree-form').onsubmit({preventDefault() {}})};
  }
  return {tab, write, rows};
}

test('saving in one tab preserves the other tab draft and its base revision', async t => {
  const {tab} = workspace(t);
  const a = await tab(), b = await tab();
  a.source.input('{:v 1}');
  await settle();
  b.source.input('{:v 2}');
  await settle();
  await a.save();
  b.controller.update(1, true);
  await settle();

  const reopened = await tab();
  assert.equal(reopened.source.text, '{:v 2}');
  assert.match(reopened.el('tree-revision').textContent, /Draft based on revision 0\. Current revision: 1/);
  assert.equal(reopened.el('save-tree').disabled, true);
});

test('saved drafts can be selected and legacy drafts remain recoverable', async t => {
  const {tab, write} = workspace(t);
  write({source:'{:legacy true}', revision:0}, 'slab');
  write({source:'{:new true}', revision:0, savedAt:100}, ['slab', 'new']);
  write({source:'{:other true}', revision:0, savedAt:200}, ['other', 'new']);

  const editor = await tab();
  assert.equal(editor.source.text, '{:new true}');
  const picker = editor.el('saved-tree-drafts');
  assert.equal(picker.hidden, false);
  picker.value = '1';
  await picker.onchange();
  assert.equal(editor.source.text, '{:legacy true}');
  await editor.save();
  assert.equal((await tab()).source.text, '{:new true}');
});

test('submitting a recovered draft consumes that version after server formatting', async t => {
  const {tab, write} = workspace(t, {normalize: text => text + '\n'});
  write({source:'{:legacy true}', revision:0}, 'slab');
  const editor = await tab();
  assert.equal(editor.source.text, '{:legacy true}');
  await editor.save();

  const reopened = await tab();
  assert.equal(reopened.source.text, '{:legacy true}\n');
  assert.equal(reopened.el('save-tree').disabled, true);
});

test('saving a recovered version preserves a newer edit in the original tab', async t => {
  const {tab} = workspace(t);
  const a = await tab();
  a.source.input('{:v 1}');
  await settle();
  const recovering = await tab();
  assert.equal(recovering.source.text, '{:v 1}');
  a.source.input('{:v 2}');
  await settle();
  await recovering.save();
  assert.equal((await tab()).source.text, '{:v 2}');
});
