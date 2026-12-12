import {test} from 'node:test';
import assert from 'node:assert/strict';
import {tools, readLayout, splitPane, closePane, visibleTools, selectTool} from '../../../resources/ncad/cad_api/web/project-panes.mjs';

test('nested splits, swaps, restoration and closing keep one instance per tool', () => {
  let layout = 'model';
  for(let n=1; n<tools.length; n++) layout = splitPane(layout, 'model', n%2 ? 'right' : 'down');
  assert.deepEqual(new Set(visibleTools(layout)), new Set(tools));
  assert.deepEqual(splitPane(layout, 'model', 'down'), layout);
  layout = selectTool(layout, 'tree','drawing');
  assert.deepEqual(readLayout(JSON.stringify(layout)),layout);
  for (const tool of tools.slice(1)) layout = closePane(layout,tool);
  assert.equal(closePane(layout,'model'),'model');
});

test('bad layouts fall back to one pane', () => {
  for (const saved of ['{', 'null', '"unknown"', '{"axis":"down","ratio":50,"first":"model","second":"model"}'])
    assert.equal(readLayout(saved),'model');
});
