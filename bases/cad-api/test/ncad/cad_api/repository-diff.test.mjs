import assert from 'node:assert/strict';
import test from 'node:test';
import {diffLines} from '../../../resources/ncad/cad_api/web/repository-diff.mjs';

test('repository diff preserves common lines, removals and additions', () => {
  assert.deepEqual(diffLines('a\nb\nc\nd\n', 'a\nB\nc\ne\nd\n'), [
    {kind:'same', text:'a\n'}, {kind:'removed', text:'b\n'}, {kind:'added', text:'B\n'},
    {kind:'same', text:'c\n'}, {kind:'added', text:'e\n'}, {kind:'same', text:'d\n'}
  ]);
  assert.deepEqual(diffLines('', ''), []);
  assert.deepEqual(diffLines('a', 'a\n'), [{kind:'removed', text:'a'}, {kind:'added', text:'a\n'}]);
});

test('very large diffs still preserve the text of both revisions', () => {
  const before = 'a\n' + 'before\n'.repeat(2000) + 'z\n';
  const after = 'a\n' + 'after\n'.repeat(2000) + 'z\n';
  const chunks = diffLines(before, after);
  assert.deepEqual(chunks.map(x => x.kind), ['same', 'removed', 'added', 'same']);
  const reconstruct = ignore => chunks.filter(x => x.kind !== ignore).map(x => x.text).join('');
  assert.equal(reconstruct('added'), before);
  assert.equal(reconstruct('removed'), after);
});
