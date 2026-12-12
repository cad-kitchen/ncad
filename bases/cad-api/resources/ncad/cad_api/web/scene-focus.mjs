import {locale, t} from './i18n.mjs';
import {focusFootprint, moveBoxFace} from './viewer-clip.mjs';
import {viewId} from './views.mjs';

const byId = id => document.getElementById(id);
const measure = new Intl.NumberFormat(locale, {maximumFractionDigits: 2});
const mm = value => t('{value} mm', {value: measure.format(value)});
const clamp = (value, min, max) => Math.min(max, Math.max(min, value));
const sameBox = (a, b) => a && b && ['min', 'max'].every(side => a[side].every((v,k) => v === b[side][k]));
const svg = name => document.createElementNS('http://www.w3.org/2000/svg', name);

export function createSceneFocus(viewer, {beforeSelect, cameraChanged, clipChanged, read, write}) {
  const overlay = byId('scene-focus-box'), outline = overlay.firstElementChild, handles = byId('scene-focus-handles');
  const toggle = byId('scene-focus-toggle'), controls = byId('scene-focus-controls');
  const tools = byId('scene-focus-tools'), list = byId('scene-focus-list'), choose = byId('scene-focus-choose');
  const cancelButton = byId('scene-focus-cancel'), rename = byId('scene-focus-rename'), remove = byId('scene-focus-delete');
  const renameForm = byId('scene-focus-name-form'), nameInput = byId('scene-focus-name');
  const status = byId('scene-focus-status'), retryButton = byId('scene-focus-retry');
  let extent, box, fullCamera, choosing, drag, draft, currentId, retry, error;
  let enabled = false, loaded = false, loading = false, saving = false, naming = false;
  const records = new Map();
  const current = () => records.get(currentId);
  const busy = () => loading || saving;
  const active = () => Boolean(extent && enabled && !choosing && box);

  function faceRange(source, side, axis) {
    const a = extent.min[axis], b = extent.max[axis], pad = Math.max(1, (b-a)*.05);
    const gap = Math.min(1, source.max[axis] - source.min[axis]);
    return side === 'min'
      ? [Math.min(a-pad, source.min[axis]), source.max[axis]-gap]
      : [source.min[axis]+gap, Math.max(b+pad, source.max[axis])];
  }

  function pointOnFace(side, axis) {
    return box[side].map((v,k) => k === axis ? v : (box.min[k] + box.max[k])/2);
  }

  const grips = [0,1,2].map(axis => ['min','max'].map(side => {
    const g = svg('g'), title = svg('title'), hit = svg('circle'), arrow = svg('path');
    const label = t(side === 'min' ? '{axis} minimum face' : '{axis} maximum face', {axis:'XYZ'[axis]});
    g.classList.add('focus-grip');
    Object.assign(g.dataset,{axis,side});
    g.setAttribute('role','slider');
    g.setAttribute('tabindex','0');
    g.setAttribute('aria-label',label);
    title.textContent = label;
    hit.setAttribute('r','13');
    arrow.setAttribute('d','M-4,-5 L6,0 L-4,5 Z');
    g.append(title, hit, arrow);
    handles.append(g);
    g.onkeydown = event => {
      if (!active() || busy() || drag || !['ArrowUp','ArrowDown','ArrowRight','ArrowLeft'].includes(event.key)) return;
      event.preventDefault();
      const direction = ['ArrowUp','ArrowRight'].includes(event.key) ? 1 : -1;
      const next = adjust(box, side, axis, box[side][axis] + direction*(event.shiftKey ? 10 : 1));
      if (next !== box) { box = next; persist(); }
    };
    return g;
  }));

  function redraw() {
    const region = extent && (choosing ? draft ?? box : active() ? box : null);
    overlay.toggleAttribute('hidden', !choosing && !region);
    handles.toggleAttribute('hidden', !region || Boolean(choosing));
    const {width, height} = overlay.getBoundingClientRect();
    if (!region || !width || !height) {
      outline.removeAttribute('d');
      return;
    }
    overlay.setAttribute('viewBox', `0 0 ${width} ${height}`);
    const {min: [x0, y0, z0 = extent.max[2]], max: [x1, y1, z1 = extent.max[2]]} = region;
    const points = z => [[x0,y0,z], [x1,y0,z], [x1,y1,z], [x0,y1,z]].map(viewer.projectPoint);
    const ring = ps => 'M' + ps.join('L') + 'Z';
    const top = points(z1);
    if (choosing) {
      outline.setAttribute('d', ring(top));
      return;
    }
    const bottom = points(z0);
    outline.setAttribute('d', ring(top) + ring(bottom) + top.map((p, i) => `M${p}L${bottom[i]}`).join(''));
    for (const [axis, pair] of grips.entries()) {
      const centers = ['min','max'].map(side => viewer.projectPoint(pointOnFace(side, axis)));
      const [dx,dy] = centers[1].map((v,k) => v-centers[0][k]);
      const distance = Math.hypot(dx,dy);
      const dir = distance > 1e-4 ? [dx/distance,dy/distance] : [0,-1];
      // Thin boxes and orthogonal views may project opposite face centers onto
      // the same pixels. Spread their grips along the axis without moving the faces.
      const offset = Math.max(0,30-distance)/2;
      for (const [index, grip] of pair.entries()) {
        const sign = index ? 1 : -1, side = grip.dataset.side;
        const [x,y] = centers[index].map((v,k) => v+dir[k]*offset*sign);
        grip.setAttribute('transform', `translate(${x} ${y}) rotate(${Math.atan2(dir[1]*sign,dir[0]*sign)*180/Math.PI})`);
        const [min,max] = faceRange(box, side, axis), value = box[side][axis];
        grip.setAttribute('aria-valuemin',min);
        grip.setAttribute('aria-valuemax',max);
        grip.setAttribute('aria-valuenow',value);
        grip.setAttribute('aria-valuetext',mm(value));
        grip.setAttribute('aria-disabled',String(busy()));
      }
    }
  }

  function apply() {
    const on = active(), waiting = busy();
    toggle.disabled = !extent || waiting;
    toggle.setAttribute('aria-pressed', String(on || Boolean(choosing)));
    controls.hidden = !on && !choosing && !error && !waiting;
    tools.hidden = !on || naming;
    renameForm.hidden = !on || !naming;
    cancelButton.hidden = !choosing;
    retryButton.hidden = !retry || waiting;
    for (const control of [list, choose, rename, nameInput, renameForm.querySelector('button')]) control.disabled = waiting;
    remove.disabled = waiting || !current();
    overlay.toggleAttribute('data-selecting', Boolean(choosing));
    overlay.toggleAttribute('data-resizing', drag?.kind === 'face');
    viewer.setFocusBox(on ? box : null);
    clipChanged(on ? box : null);
    if (choosing) status.textContent = t('Drag a rectangle in the top view.');
    else if (error) status.textContent = t(error.message);
    else if (loading) status.textContent = t('Loading section boxes…');
    else if (saving) status.textContent = t('Saving…');
    else if (on) status.textContent = t('Area {width} × {height} mm', {
      width: measure.format(box.max[0] - box.min[0]), height: measure.format(box.max[1] - box.min[1])
    });
    else status.textContent = '';
    redraw();
  }

  function renderList() {
    const items = [...records.values()].map(({id,focusBox}) => new Option(focusBox.name, id));
    if (box && !current()) items.unshift(new Option(t('From saved 3D view'), ''));
    list.replaceChildren(...items);
    if (current()) list.value = currentId;
    const label = t(current() ? 'Rename section box' : 'Save section box');
    rename.setAttribute('aria-label',label);
    rename.title = label;
  }

  async function load() {
    if (loaded) return true;
    if (loading) return false;
    loading = true;
    error = retry = null;
    apply();
    try {
      const {boxes} = await read();
      for (const row of boxes) records.set(row.id,row);
      const match = box ? boxes.find(row => sameBox(row.focusBox.box,box)) : boxes[0];
      if (match) {
        currentId = match.id;
        box = match.focusBox.box;
      }
      loaded = true;
      renderList();
      return true;
    } catch (problem) {
      error = problem;
      retry = () => enabled ? load() : toggle.onclick();
      return false;
    } finally { loading = false; apply(); }
  }

  function defaultName() {
    const names = new Set([...records.values()].map(row => row.focusBox.name));
    let n=1;
    while (names.has(t('Box {number}', {number:n}))) n++;
    return t('Box {number}', {number:n});
  }

  async function save(row, deleting = false) {
    if (busy()) return;
    saving = true;
    error = retry = null;
    apply();
    try {
      const result = deleting && !row.version ? row :
        await write({id:row.id, expectedVersion:row.version, focusBox:deleting ? null : row.focusBox});
      if (deleting) {
        records.delete(row.id);
        const first = records.values().next().value;
        currentId = first?.id;
        box = first?.focusBox.box;
        if (box) { viewer.setFocusBox(box); viewer.fit(); }
        else leave();
      } else records.set(result.id,result);
      renderList();
    } catch (problem) {
      error = problem;
      retry = () => save(row,deleting);
    } finally { saving = false; apply(); }
  }

  function persist(name = current()?.focusBox.name ?? defaultName()) {
    const row = {id:currentId ?? viewId(), version:current()?.version ?? 0, focusBox:{name,box}};
    currentId = row.id;
    records.set(row.id,row);
    renderList();
    void save(row);
  }

  function leave() {
    enabled = false;
    naming = false;
    apply();
    if (fullCamera) viewer.restoreCamera(fullCamera);
    else viewer.fit();
    cameraChanged();
  }

  function start() {
    if (!extent || choosing || busy()) return;
    beforeSelect();
    error = retry = null;
    naming = false;
    choosing = viewer.cameraState();
    apply();
    viewer.setProjection('ortho');
    viewer.setView('top', true);
    cameraChanged();
    cancelButton.focus({preventScroll: true});
  }

  function finish(region) {
    if (!choosing) return;
    const camera = choosing, pointer = drag?.id;
    choosing = drag = draft = null;
    if (pointer != null && overlay.hasPointerCapture(pointer)) overlay.releasePointerCapture(pointer);
    if (region) {
      if (!enabled) fullCamera = camera;
      const bottom = Math.floor(extent.min[2]);
      const top = Math.max(bottom + 1, Math.ceil(extent.max[2]));
      box = {min: [...region.min,bottom], max: [...region.max,top]};
      currentId = undefined;
      enabled = true;
    }
    apply();
    viewer.restoreCamera(camera);
    if (region) {
      viewer.fit();
      persist();
    }
    cameraChanged();
    if (region) list.focus({preventScroll:true});
    else toggle.focus({preventScroll:true});
  }

  toggle.onclick = async () => {
    if (choosing) return finish();
    if (!extent || busy()) return;
    if (drag?.kind === 'face') finishFace(false);
    if (enabled) return leave();
    if (!await load()) return;
    if (!box) return start();
    fullCamera = viewer.cameraState();
    enabled = true;
    apply();
    viewer.fit();
    cameraChanged();
  };
  choose.onclick = start;
  cancelButton.onclick = () => finish();
  retryButton.onclick = () => retry?.();
  list.onchange = () => {
    const row = records.get(list.value);
    if (!row || busy()) return;
    error = retry = null;
    currentId = row.id;
    box = row.focusBox.box;
    renderList();
    apply();
    viewer.fit();
  };
  rename.onclick = () => {
    naming = true;
    nameInput.value = current()?.focusBox.name ?? defaultName();
    apply();
    nameInput.select();
    nameInput.focus();
  };
  byId('scene-focus-cancel-name').onclick = () => {
    naming = false;
    apply();
    rename.focus();
  };
  renameForm.onsubmit = event => {
    event.preventDefault();
    const name = nameInput.value.trim();
    if (!name || busy()) return;
    naming = false;
    persist(name);
  };
  remove.onclick = () => {
    const row = current();
    if (row && window.confirm(t('Delete {name}?', {name:row.focusBox.name}))) void save(row,true);
  };
  function adjust(source, side, axis, coord) {
    return moveBoxFace(source,side,axis,clamp(coord,...faceRange(source,side,axis)));
  }
  function planPoint(event) {
    return viewer.planePoint(event.clientX, event.clientY, extent.max[2]);
  }

  overlay.onpointerdown = event => {
    if (drag || busy() || event.button !== 0) return;
    if (choosing) {
      const point = planPoint(event);
      if (!point) return;
      drag = {kind:'new', id:event.pointerId, point, pixel:[event.clientX,event.clientY]};
      draft = null;
    } else {
      const grip = event.target.closest('.focus-grip');
      if (!active() || !grip) return;
      const side = grip.dataset.side, axis = +grip.dataset.axis, sign = side === 'min' ? -1 : 1;
      const delta = viewer.dragAxis(event.clientX,event.clientY,pointOnFace(side,axis),axis,sign);
      drag = {kind:'face', id:event.pointerId, source:box, side, axis, delta};
      grip.focus({preventScroll:true});
      overlay.setAttribute('data-resizing','');
    }
    overlay.setPointerCapture(event.pointerId);
    event.preventDefault();
    redraw();
  };
  function resizeFace(event) {
    const {source,side,axis,delta} = drag;
    box = adjust(source,side,axis,source[side][axis]+delta(event.clientX,event.clientY));
    apply();
  }
  function finishFace(commit) {
    if (drag?.kind !== 'face') return;
    const {id,source} = drag;
    drag = null;
    if (overlay.hasPointerCapture(id)) overlay.releasePointerCapture(id);
    if (!commit) box = source;
    if (commit && !sameBox(box,source)) persist();
    else apply();
  }
  overlay.onpointermove = event => {
    if (drag?.id !== event.pointerId) return;
    if (drag.kind === 'face') return resizeFace(event);
    const point = planPoint(event);
    draft = point && focusFootprint(drag.point, point, extent);
    redraw();
  };
  overlay.onpointerup = event => {
    if (drag?.id !== event.pointerId) return;
    if (drag.kind === 'face') {
      resizeFace(event);
      return finishFace(true);
    }
    const moved = Math.hypot(event.clientX - drag.pixel[0], event.clientY - drag.pixel[1]) >= 5;
    const point = moved && planPoint(event);
    const region = point && focusFootprint(drag.point, point, extent);
    if (region) finish(region);
    else dropDraft(event);
  };
  function dropDraft(event) {
    if (drag?.id !== event.pointerId) return;
    if (drag.kind === 'face') return finishFace(false);
    drag = draft = null;
    redraw();
  }
  overlay.onpointercancel = overlay.onlostpointercapture = dropDraft;
  function cancel() {
    if (choosing) finish();
    else if (drag?.kind === 'face') finishFace(false);
  }
  window.addEventListener('keydown', event => {
    if (event.key === 'Escape' && (choosing || drag)) cancel();
  });

  return {
    redraw,
    cancel,
    scene(ready) {
      cancel();
      const [min, max] = viewer.bounds();
      extent = ready ? {min,max} : null;
      apply();
    },
    snapshot: () => enabled ? box : null,
    restore(saved) {
      cancel();
      if (saved && !enabled) fullCamera = viewer.cameraState();
      enabled = Boolean(saved);
      naming = false;
      if (saved) {
        box = saved;
        currentId = [...records.values()].find(row => sameBox(row.focusBox.box,saved))?.id;
        void load();
      }
      renderList();
      apply();
    }
  };
}
