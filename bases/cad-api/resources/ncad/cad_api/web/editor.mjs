import {t} from './i18n.mjs';
import {readEditorPreferences} from './editor-preferences.mjs';
import {
  basicSetup, clojure, clojureLanguage, EditorState, EditorView, foldEffect, foldInside,
  foldNodeProp, HighlightStyle, openSearchPanel, StreamLanguage, syntaxHighlighting,
  syntaxTree, tags, unfoldAll
} from './vendor/codemirror.mjs';

const theme = EditorView.theme({
  '&': {backgroundColor: 'var(--surface)', color: 'var(--ink)', fontSize: 'var(--editor-font-size, 13px)'},
  '.cm-gutters': {backgroundColor: 'var(--paper)', color: 'var(--muted)', borderRight: '1px solid var(--line)'},
  '.cm-content': {padding: '12px 0', caretColor: 'var(--ink)'},
  '.cm-line': {paddingInline: '12px'},
  '.cm-foldPlaceholder': {
    backgroundColor: 'var(--surface-soft)', borderColor: 'var(--line)', color: 'var(--muted)'
  },
  '.cm-activeLine, .cm-activeLineGutter': {backgroundColor: 'var(--surface-soft)'},
  '.cm-selectionBackground, &.cm-focused > .cm-scroller > .cm-selectionLayer .cm-selectionBackground': {
    backgroundColor: 'var(--line)'
  },
  '.cm-selectionMatch, .cm-searchMatch, .cm-matchingBracket': {backgroundColor: 'var(--surface-soft)', outline: '1px solid var(--line)'},
  '.cm-searchMatch.cm-searchMatch-selected': {backgroundColor: 'var(--line)', outlineColor: 'var(--ink)'},
  '.cm-nonmatchingBracket, .cm-specialChar': {color: 'var(--ink)', textDecoration: 'underline'},
  '.cm-panels': {backgroundColor: 'var(--paper)', color: 'var(--ink)'}
});

const highlights = HighlightStyle.define([
  {tag: [tags.keyword, tags.atom], color: '#493b70', fontWeight: '600'},
  {tag: tags.string, color: '#285e46'},
  {tag: [tags.number, tags.bool, tags.null], color: '#765319'},
  {tag: tags.bracket, color: 'var(--muted)'},
  {tag: tags.comment, color: 'var(--muted)', fontStyle: 'italic'}
]);

function isDocumentMap(node) {
  if (node?.name !== 'Map') return false;
  let parent = node.parent;
  while (parent?.name === 'Meta') parent = parent.parent;
  return parent?.name === 'Program';
}

function unmeta(node) {
  while (node?.name === 'Meta') node = node.lastChild;
  return node;
}

function sectionRange(node, doc, keepHeading) {
  node = unmeta(node);
  if (node?.name === 'Set') node = node.lastChild;
  if (!node || !['Map', 'Vector', 'List'].includes(node.name) || node.lastChild?.type.isError) return null;
  const range = foldInside(node);
  if (!range) return null;
  const lineEnd = doc.lineAt(range.from).to;
  if (lineEnd >= range.to) return null;
  return keepHeading ? {from:lineEnd, to:range.to} : range;
}

function projectFold(node, {doc}) {
  if (isDocumentMap(node)) return null;
  let parent = node.parent;
  while (parent?.name === 'Meta') parent = parent.parent;
  return sectionRange(node, doc, !isDocumentMap(parent));
}

const projectLanguage = clojureLanguage.configure({
  props: [foldNodeProp.add({'Map Vector List': projectFold})]
});

export function sectionFoldRanges(state) {
  const {doc} = state;
  const parsed = syntaxTree(state);
  const tree = parsed.length === doc.length ? parsed : projectLanguage.parser.parse(doc.toString());
  const ranges = [];
  for (let form = tree.topNode.firstChild; form; form = form.nextSibling) {
    const node = unmeta(form);
    if (node?.name === 'Map') {
      // Fold values in EDN maps while keeping their keys visible.
      let isValue = false;
      for (let child = node.firstChild?.nextSibling; child && child.to < node.to; child = child.nextSibling) {
        if (['LineComment', 'Discard'].includes(child.name)) continue;
        const range = isValue && sectionRange(child, doc, false);
        if (range) ranges.push(range);
        isValue = !isValue;
      }
    } else {
      const range = sectionRange(node, doc, true);
      if (range) ranges.push(range);
    }
  }
  return ranges;
}

function collapseSections(view) {
  const effects = sectionFoldRanges(view.state).map(range => foldEffect.of(range));
  if (effects.length) view.dispatch({effects});
}

// Break minified forms at reader-token boundaries. Never reprint literals or metadata.
export function formatCommandSource(source, width = 88) {
  if (source.length <= width || source.length > 100_000 || /[\r\n]/.test(source)) return source;
  const tree = clojureLanguage.parser.parse(source);
  let valid = true;
  tree.iterate({enter: node => { if (node.type.isError) valid = false; }});
  if (!valid) return source;
  const chunks = [];
  let offset = 0, column = 0;
  function copy(to) {
    if (to === offset) return;
    chunks.push(source.slice(offset, to));
    column += to - offset;
    offset = to;
  }
  function lineBreak(to, indent) {
    const gap = source.slice(offset, to);
    if (!/^[\t ,]+$/.test(gap)) return;
    chunks.push(gap.trimEnd(), '\n', ' '.repeat(indent));
    offset = to;
    column = indent;
  }
  function visit(node, depth) {
    copy(node.from);
    if (depth < 32 && column + node.to - node.from > width) {
      const {name} = node;
      const indent = Math.min(32, column + (name === 'List' ? 2 : 1));
      const op = name === 'List' && node.firstChild?.nextSibling;
      const fn = op && /^(?:fn|fn\*)$/.test(source.slice(op.from, op.to));
      let n = 0;
      for (let child = node.firstChild; child; child = child.nextSibling) {
        if (['(', ')', '[', ']', '{', '}', 'Discard'].includes(child.name)) {
          copy(child.to);
          continue;
        }
        const breakBefore = name === 'List' && n > 0 && !(fn && n === 1 && child.name === 'Vector')
          || name === 'Map' && n > 0 && n % 2 === 0
          || name === 'Vector' && n > 0 && column + child.to - offset > width;
        if (breakBefore) lineBreak(child.from, indent);
        visit(child, depth + 1);
        n++;
      }
    }
    copy(node.to);
  }
  visit(tree.topNode, 0);
  return chunks.join('');
}

export function mountEditor(parent, source, {
  editable = false, sections = false, plain = false, wrap = false, onChange, label = t('Clojure source')
} = {}) {
  const nonce = document.querySelector('meta[name="ncad-style-nonce"]').content;
  const prefs = readEditorPreferences();
  parent.style.setProperty('--editor-font-size', prefs.fontSize + 'px');
  const wrapLines = prefs.wrap === 'auto' ? wrap : prefs.wrap === 'on';
  const extensions = [
    basicSetup, EditorState.readOnly.of(!editable), EditorView.editable.of(editable), EditorView.cspNonce.of(nonce),
    EditorView.updateListener.of(update => { if (update.docChanged) onChange?.(update.state.doc.toString()); }),
    EditorView.contentAttributes.of({tabindex: '0', 'aria-label': label}),
    wrapLines ? EditorView.lineWrapping : [],
    plain ? [] : sections ? projectLanguage : StreamLanguage.define(clojure), theme, syntaxHighlighting(highlights)
  ];
  const view = new EditorView({parent, doc: source, extensions});
  if (sections && !plain && (prefs.fold === 'always' || (prefs.fold === 'large' && view.state.doc.lines >= 200))) {
    collapseSections(view);
  }
  return {
    replaceSource(text) {
      if (text === view.state.doc.toString()) return;
      const {anchor, head} = view.state.selection.main;
      const scroll = view.scrollDOM.scrollTop;
      // A server revision starts its own undo history. Keep the mounted view and cursor.
      view.setState(EditorState.create({doc:text, extensions,
        selection:{anchor:Math.min(anchor,text.length), head:Math.min(head,text.length)}}));
      view.scrollDOM.scrollTop = scroll;
    },
    destroy: () => view.destroy(),
    search: () => openSearchPanel(view),
    collapseSections: () => collapseSections(view),
    expandAll: () => unfoldAll(view),
    selectAll: () => {
      view.dispatch({selection: {anchor: 0, head: view.state.doc.length}});
      view.focus();
    }
  };
}
