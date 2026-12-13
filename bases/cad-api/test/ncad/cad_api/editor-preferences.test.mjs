import assert from 'node:assert/strict';
import {test} from 'node:test';
import {clojureLanguage, EditorState} from '../../../resources/ncad/cad_api/web/vendor/codemirror.mjs';
import {readEditorPreferences} from '../../../resources/ncad/cad_api/web/editor-preferences.mjs';
import {sectionFoldRanges} from '../../../resources/ncad/cad_api/web/editor.mjs';

test('editor preferences tolerate unavailable storage, malformed data and outdated values', t => {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
  t.after(() => previous ? Object.defineProperty(globalThis, 'localStorage', previous) : delete globalThis.localStorage);
  let stored;
  Object.defineProperty(globalThis, 'localStorage', {configurable:true, value:{getItem() {
    if (stored === undefined) throw Error('Storage unavailable');
    return stored;
  }}});
  const defaults = {fontSize:13, wrap:'auto', fold:'never'};
  for (const value of [undefined, null, '{}', 'broken', '{"fontSize":300,"wrap":true,"fold":"all"}']) {
    stored = value;
    assert.deepEqual(readEditorPreferences(), defaults);
  }
  stored = '{"fontSize":18,"wrap":"on","fold":"large"}';
  assert.deepEqual(readEditorPreferences(), JSON.parse(stored));
});

function foldedText(source) {
  const state = EditorState.create({doc:source, extensions:[clojureLanguage]});
  return sectionFoldRanges(state).map(({from, to}) => source.slice(from, to));
}

test('folding keeps arbitrary EDN keys, metadata, short values and Clojure function headings visible', () => {
  assert.deepEqual(foldedText('^{:kind :demo} {:a [1\n2], :b ^:private {:x 2\n:y 4}, :short []}'),
    ['1\n2', ':x 2\n:y 4']);
  assert.deepEqual(foldedText('(ns demo)\n\n(defn volume [shape]\n  (measure shape))\n\n(def name "Demo")'),
    ['\n  (measure shape)']);
});
