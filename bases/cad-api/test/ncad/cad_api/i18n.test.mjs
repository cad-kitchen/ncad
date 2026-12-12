import assert from 'node:assert/strict';
import {test} from 'node:test';
import {locale, t} from '../../../resources/ncad/cad_api/web/i18n.mjs';

test('interface messages and formatting use English', () => {
  assert.equal(locale, 'en-GB');
  assert.equal(t('General settings'), 'General settings');
  assert.equal(t('Journal'), 'Journal');
});

test('interpolation leaves replacement text and missing placeholders literal', () => {
  assert.equal(t('Revision {before} → {after}', {before:26, after:27}), 'Revision 26 → 27');
  assert.equal(t('Delete {name}?', {name:'Section $& {name}'}), 'Delete Section $& {name}?');
  assert.equal(t('Missing {value}', {}), 'Missing {value}');
});
