import {t} from './i18n.mjs';

export const tools = ['model', 'drawing', 'tree', 'specifications', 'commands', 'statistics'];

export function visibleTools(node) {
  return typeof node === 'string' ? [node] : [...visibleTools(node.first), ...visibleTools(node.second)];
}

export function readLayout(value) {
  const seen = new Set();
  function valid(node, depth) {
    if (depth >= tools.length) return false;
    if (typeof node === 'string') {
      if (!tools.includes(node) || seen.has(node)) return false;
      seen.add(node);
      return true;
    }
    return node && ['right', 'down'].includes(node.axis) && Number.isFinite(node.ratio)
      && node.ratio >= 10 && node.ratio <= 90 && valid(node.first, depth+1) && valid(node.second, depth+1);
  }
  try {
    const node = JSON.parse(value);
    if (valid(node, 0)) return node;
  } catch { /* Older or interrupted local saves start with the default layout. */ }
  return 'model';
}

function mapLeaves(node, fn) {
  if (typeof node === 'string') return fn(node);
  const first = mapLeaves(node.first, fn), second = mapLeaves(node.second, fn);
  return first && second ? {...node, first, second} : first ?? second;
}

export function selectTool(layout, from, to) {
  return mapLeaves(layout, tool => tool === from ? to : tool === to ? from : tool);
}

export function splitPane(layout, from, axis) {
  const used = visibleTools(layout);
  const next = tools.find(tool => !used.includes(tool));
  return next ? mapLeaves(layout, tool => tool === from ? {axis, ratio:50, first:from, second:next} : tool) : layout;
}

export function closePane(layout, from) {
  return mapLeaves(layout, tool => tool === from ? null : tool) ?? layout;
}

export function mountPanes(root, projectId, changed) {
  const storageKey = 'ncad.panes.1.' + projectId;
  let layout = 'model';
  try { layout = readLayout(localStorage.getItem(storageKey)); } catch {}
  const header = root.querySelector('.pane-header').cloneNode(true);
  const panels = new Map([...header.querySelectorAll('[data-tool]')].map(tab =>
    [tab.dataset.tool, document.getElementById(tab.getAttribute('aria-controls'))]));
  const parked = document.createElement('div');
  parked.hidden = true;
  root.after(parked);

  function save() { try { localStorage.setItem(storageKey, JSON.stringify(layout)); } catch {} }

  function separator(node, frame) {
    const across = node.axis === 'right';
    const bar = document.createElement('div');
    bar.className = 'pane-divider';
    bar.tabIndex = 0;
    bar.setAttribute('role','separator');
    bar.setAttribute('aria-label', t('Resize panes'));
    bar.setAttribute('aria-orientation', across ? 'vertical' : 'horizontal');
    bar.setAttribute('aria-valuemin','10');
    bar.setAttribute('aria-valuemax','90');
    function size(ratio) {
      node.ratio = Math.max(10, Math.min(90, Math.round(ratio)));
      frame.style.setProperty('--first', node.ratio + 'fr');
      frame.style.setProperty('--second', (100 - node.ratio) + 'fr');
      bar.setAttribute('aria-valuenow', String(node.ratio));
    }
    size(node.ratio);
    bar.onpointerdown = e => { if (e.button === 0) bar.setPointerCapture(e.pointerId); };
    bar.onpointermove = e => {
      if (!bar.hasPointerCapture(e.pointerId)) return;
      const rect = frame.getBoundingClientRect();
      size(100 * (across ? (e.clientX-rect.left)/rect.width : (e.clientY-rect.top)/rect.height));
    };
    bar.onlostpointercapture = save;
    bar.onkeydown = e => {
      const delta = across ? {ArrowLeft:-5, ArrowRight:5} : {ArrowUp:-5, ArrowDown:5};
      if (!delta[e.key]) return;
      e.preventDefault();
      size(node.ratio + delta[e.key]);
      save();
    };
    return bar;
  }

  function render(focusTool) {
    const visible = visibleTools(layout);
    // Keep each tool's existing canvas/editor, listeners and selections when moving it.
    function build(node) {
      if (typeof node !== 'string') {
        const branch = document.createElement('div');
        branch.className = 'pane-branch split-' + node.axis;
        branch.append(build(node.first), separator(node, branch), build(node.second));
        return branch;
      }
      const pane = document.createElement('section'), bar = header.cloneNode(true);
      pane.className = 'pane work-pane';
      pane.dataset.activeTool = node;
      for (const tab of bar.querySelectorAll('[data-tool]')) {
        const tool = tab.dataset.tool, active = tool === node;
        tab.id = node + '-pane-' + tool + '-tab';
        tab.setAttribute('aria-selected', String(active));
        tab.tabIndex = active ? 0 : -1;
        tab.onclick = () => {
          if (!active) apply(selectTool(layout, node, tool), tool);
        };
        tab.onkeydown = e => {
          const tabs = [...bar.querySelectorAll('[data-tool]')], i = tabs.indexOf(tab);
          const target = {Home:0, End:tabs.length-1, ArrowLeft:(i+tabs.length-1)%tabs.length, ArrowRight:(i+1)%tabs.length}[e.key];
          if (target !== undefined) { e.preventDefault(); tabs[target].click(); }
        };
        if (active) panels.get(tool).setAttribute('aria-labelledby', tab.id);
      }
      const picker = document.createElement('select');
      picker.className = 'pane-tool-picker';
      picker.setAttribute('aria-label', t('Project workspace'));
      for (const tab of bar.querySelectorAll('[data-tool]')) picker.add(new Option(tab.textContent, tab.dataset.tool));
      picker.value = node;
      picker.onchange = () => apply(selectTool(layout, node, picker.value), picker.value);
      bar.prepend(picker);
      for (const button of bar.querySelectorAll('[data-pane-action]')) {
        const action = button.dataset.paneAction;
        button.hidden = action === 'close' && visible.length === 1;
        button.disabled = action !== 'close' && visible.length === tools.length;
        button.onclick = () => {
          const next = action === 'close' ? closePane(layout, node) : splitPane(layout, node, action);
          apply(next, action === 'close' ? visibleTools(next)[0] : visibleTools(next).find(tool => !visible.includes(tool)));
        };
      }
      const panel = panels.get(node);
      panel.hidden = false;
      pane.append(bar, panel);
      return pane;
    }
    for (const [tool, panel] of panels) {
      if (!visible.includes(tool)) { panel.hidden = true; parked.append(panel); }
    }
    root.replaceChildren(build(layout));
    if (focusTool) {
      const pane = root.querySelector('[data-active-tool="'+focusTool+'"]');
      const picker = pane.querySelector('select');
      (picker.offsetWidth ? picker : pane.querySelector('[aria-selected=true]')).focus({preventScroll:true});
    }
  }
  function apply(next, focusTool) {
    layout = next;
    render(focusTool);
    save();
    changed();
  }
  render();
  return {
    visible: tool => visibleTools(layout).includes(tool),
    showModel() {
      if (!visibleTools(layout).includes('model')) apply(selectTool(layout, 'drawing', 'model'), 'model');
    }
  };
}
