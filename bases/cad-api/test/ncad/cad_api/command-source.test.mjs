import assert from 'node:assert/strict';
import {test} from 'node:test';
import {clojureLanguage} from '../../../resources/ncad/cad_api/web/vendor/codemirror.mjs';
import {formatCommandSource} from '../../../resources/ncad/cad_api/web/editor.mjs';

function tokens(source) {
  const values = [];
  clojureLanguage.parser.parse(source).iterate({
    enter(node) {
      if (!node.node.firstChild) values.push([node.name, source.slice(node.from, node.to)]);
    }
  });
  return values;
}

test('long command source is formatted without changing Clojure tokens', () => {
  const original = String.raw`(fn [doc] (with-meta doc (-> (meta doc) (update-in [:batch :types :layout] conj {:row ^{:label "two  spaces\t"} [:slab {:id "floor" :checked #?(:clj true :cljs false)}], :find #"hi goodbye", :letter \space, :ids #{1 2}, :discard #_ :old :new}))))`;
  const preview = formatCommandSource(original);
  assert.match(preview, /^\(fn \[doc\]\n  \(with-meta/);
  assert.deepEqual(tokens(preview), tokens(original));
});

test('already formatted, short, malformed, and very large sources stay as supplied', () => {
  const malformed = '(fn [doc] (very-long-symbol ' + 'name '.repeat(30);
  for (const original of ['(fn [doc] doc)', '(fn [doc]\n  ;; comment\n  doc)', malformed, 'word '.repeat(20_001)]) {
    assert.equal(formatCommandSource(original), original);
  }
});
