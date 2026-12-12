import { createDrawingViewer } from './drawing-viewer.mjs';

const byId = id => document.getElementById(id);
const svgNS = 'http://www.w3.org/2000/svg';

function graphic(tag, attributes) {
  const node = document.createElementNS(svgNS, tag);
  for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
  return node;
}

function sectionGuide(viewer, {x, y, width, height, top, depth, axis, sectionHeight}) {
  const alongY = axis === 'y';
  const line = alongY ? [[x + width / 2, y], [x + width / 2, y + height]]
    : [[x, y + height / 2], [x + width, y + height / 2]];
  const [dx, dy] = alongY ? [-depth, 0] : [0, depth];
  const bottom = top - (sectionHeight ?? Math.max(.1, depth));
  const plane = (u, v) => [
    [...line[0], top], [...line[1], top], [...line[1], bottom], [...line[0], bottom]
  ].map(([px, py, z]) => viewer.projectPoint([px + u, py + v, z]));
  const front = plane(0, 0), back = plane(dx, dy);
  const group = graphic('g', {class: 'section-guide'});
  const outline = (points, className) => {
    const [[x1, y1], [x2, y2], [x3, y3], [x4, y4]] = points;
    // A vertical plane becomes a line when seen directly from above.
    return Math.max(Math.hypot(x4 - x1, y4 - y1), Math.hypot(x3 - x2, y3 - y2)) < .75
      ? graphic('line', {x1, y1, x2, y2, class: className})
      : graphic('polygon', {points: points.map(point => point.join(',')).join(' '), class: className});
  };
  const limit = outline(back, 'region-depth-limit');
  const halo = limit.cloneNode();
  halo.setAttribute('class', 'region-depth-halo');
  group.append(graphic('path', {class: 'region-depth-edges',
    d: front.map((point, i) => `M${point.join(' ')}L${back[i].join(' ')}`).join('')}),
  halo, limit, outline(front, 'region-cut'));

  const [cx, cy] = [(line[0][0] + line[1][0]) / 2, (line[0][1] + line[1][1]) / 2];
  const [sx, sy] = viewer.projectPoint([cx, cy, top]);
  const [ex, ey] = viewer.projectPoint([cx + dx, cy + dy, top]);
  if (Math.hypot(ex - sx, ey - sy) > .01) {
    const angle = Math.atan2(ey - sy, ex - sx) * 180 / Math.PI;
    group.append(graphic('path', {class: 'region-look', transform: `translate(${sx} ${sy}) rotate(${angle})`,
      d: 'M-26 -1.5H-8V-4.5L0 0L-8 4.5V1.5H-26Z'}));
  }
  return group;
}

export function createDrawingPanel(viewer, setTopView) {
  const overlay = byId('drawing-overlay'), canvas = byId('drawing-canvas');
  const viewport = byId('drawing-preview'), controls = byId('drawing-tools');
  const add = byId('drawing-add'), remove = byId('drawing-remove'), select = byId('drawing-regions');
  const top = byId('drawing-top'), depth = byId('drawing-depth'), style = byId('drawing-style');
  const mode = byId('drawing-mode'), axis = byId('drawing-axis'), heightInput = byId('drawing-height');
  const status = byId('drawing-status'), error = byId('drawing-error');
  let project, visible = false, regions = [], active, selecting = false, drag;
  let timer, requestedKey, request, drawingViewer, description = '';
  const current = () => regions.find(region => region.id === active);
  const storageKey = () => 'ncad.drawing.' + project.projectId;

  function save() {
    try { localStorage.setItem(storageKey(), JSON.stringify({regions, active})); } catch { /* Storage is optional. */ }
  }

  function refreshControls() {
    const region = current();
    add.hidden = !project?.drawingAvailable;
    add.disabled = !project?.bodies.length;
    add.setAttribute('aria-pressed', String(selecting));
    byId('drawing-options').hidden = !region;
    const hint = byId('drawing-hint');
    hint.hidden = Boolean(region && !selecting);
    hint.textContent = selecting ? 'Drag to select a region on the model.' :
      project?.bodies.length ? 'Click Select region.' : 'This revision has no bodies to draw.';
    remove.hidden = !region;
    select.replaceChildren(...regions.map(item => new Option(item.name, item.id)));
    if (region) {
      select.value = region.id;
      top.value = String(region.top);
      depth.value = String(region.depth);
      style.value = region.style;
      mode.value = region.mode ?? 'top';
      axis.value = region.axis ?? 'x';
      heightInput.value = String(region.sectionHeight ?? Math.max(.1, region.depth));
    }
    byId('drawing-axis-label').hidden = byId('drawing-height-label').hidden = region?.mode !== 'section';
  }

  function clearPreview() {
    drawingViewer?.clearSelection();
    viewport.hidden = controls.hidden = true;
    delete canvas.dataset.revision;
    delete canvas.dataset.mode;
    description = '';
    status.textContent = '';
    error.hidden = true;
  }

  function drawingError(message) {
    viewport.inert = true;
    controls.hidden = true;
    status.textContent = '';
    error.textContent = message;
    error.hidden = false;
  }

  function selectBar(bar) {
    const id = bar?.['body-id'] ?? bar?.id;
    const index = bar?.['instance-index'];
    viewer.setSelection(id ? {[id]: index == null ? null : [index]} : null);
    const diameter = bar?.diameter === undefined ? '' : ` Ø${bar.diameter}`;
    const frame = bar?.kind === 'frame' ? `Frame${bar['frame-mark'] ? ' ' + bar['frame-mark'] : ''} · ` : '';
    const part = {transverse: 'Transverse bar', longitudinal: 'Longitudinal bar'}[bar?.part] ?? 'Bar';
    status.textContent = bar ? `${frame}${part}${diameter} · ${description}` : description;
  }

  byId('drawing-fit').addEventListener('click', () => drawingViewer?.fit());

  function requestDrawing() {
    const region = current();
    if (!visible || !project?.drawingAvailable || !region || region.width < 0.1 || region.height < 0.1) {
      clearTimeout(timer);
      request?.abort();
      requestedKey = undefined;
      drawingViewer?.clearSelection();
      return;
    }
    const {x, y, width, height, top, depth, style, mode = 'top', axis = 'x', sectionHeight = Math.max(.1, depth)} = region;
    const body = JSON.stringify({window: {x, y, width, height, top, depth}, style, mode,
      section: mode === 'section' ? {axis, height: sectionHeight} : undefined,
      format: 'webgl', revision: project.revision});
    const key = project.projectId + ':' + project.revision + ':' + body;
    if (key === requestedKey) return;
    requestedKey = key;
    clearTimeout(timer);
    request?.abort();
    drawingViewer?.clearSelection();
    viewport.inert = true;
    const path = '/api/projects/' + project.projectId + '/drawing';
    const regionKey = `${project.projectId}:${region.id}:${mode}:${mode === 'section' ? axis : ''}`;
    timer = setTimeout(async () => {
      const controller = new AbortController();
      request = controller;
      status.textContent = 'Updating drawing…';
      error.hidden = true;
      try {
        const response = await fetch(path, {method: 'POST', headers: {'Content-Type': 'application/json'},
          body, signal: controller.signal});
        const data = await response.json();
        if (controller.signal.aborted || requestedKey !== key) return;
        if (!response.ok) throw Error(data.error?.message || 'Could not generate the drawing.');
        drawingViewer ??= createDrawingViewer({viewport, canvas,
          sheet: byId('drawing-sheet'), annotations: byId('drawing-annotations'),
          onSelect: selectBar, onError: drawingError});
        viewport.hidden = controls.hidden = false;
        drawingViewer.setDrawing(data.drawing, regionKey);
        viewport.inert = false;
        canvas.dataset.revision = String(data.revision);
        canvas.dataset.mode = data.mode;
        description = data['path-count']
          ? `${data['annotation-count']} annotations · revision ${data.revision}`
          : 'No visible edges in the selected volume.';
        status.textContent = description;
      } catch (problem) {
        if (controller.signal.aborted) return;
        requestedKey = undefined;
        drawingError(problem.message);
      }
    }, 120);
  }

  function redraw() {
    add.disabled = !project?.bodies.length || byId('scene-canvas').dataset.rendered !== 'true';
    overlay.classList.toggle('selecting', selecting);
    if (!visible || !project?.drawingAvailable) {
      if (overlay.hasChildNodes()) overlay.replaceChildren();
      return;
    }
    const rect = overlay.getBoundingClientRect();
    overlay.setAttribute('viewBox', `0 0 ${rect.width} ${rect.height}`);
    overlay.replaceChildren();
    for (const region of regions) {
      const {x, y, width, height, top, depth} = region;
      const corners = [[x,y],[x+width,y],[x+width,y+height],[x,y+height]];
      const points = corners.map(([x,y]) => viewer.projectPoint([x,y,top]));
      const selected = region.id === active;
      const group = graphic('g', {'data-region': region.id, class: selected ? 'region-active' : ''});
      if (selected && region.mode !== 'section') {
        const base = corners.map(([x,y]) => viewer.projectPoint([x,y,top-depth]));
        group.append(graphic('polygon', {points: base.map(p => p.join(',')).join(' '), class: 'region-bottom'}));
        points.forEach(([x,y], i) => group.append(graphic('line',
          {x1:x, y1:y, x2:base[i][0], y2:base[i][1], class: 'region-bottom'})));
      }
      group.append(graphic('polygon', {points: points.map(p => p.join(',')).join(' '), class: 'region-fill'}));
      if (selected && region.mode === 'section') group.append(sectionGuide(viewer, region));
      if (selected) points.forEach(([x,y], i) => group.append(graphic('rect', {
        x:x-4, y:y-4, width:8, height:8, class:'region-handle', 'data-corner':i
      })));
      overlay.append(group);
    }
  }

  function selectRegion(id) {
    active = id;
    clearPreview();
    requestedKey = undefined;
    refreshControls();
    redraw();
    requestDrawing();
  }

  function updateProject(next, show) {
    const newProject = next.projectId !== project?.projectId;
    const controlsChanged = newProject || visible !== show || next.drawingAvailable !== project?.drawingAvailable ||
      Boolean(next.bodies.length) !== Boolean(project?.bodies.length);
    if (newProject) {
      project = next;
      try {
        const saved = JSON.parse(localStorage.getItem(storageKey()));
        regions = Array.isArray(saved?.regions) ? saved.regions : [];
        active = saved?.active;
      } catch { regions = []; active = undefined; }
      selectRegion(active);
    }
    project = next;
    visible = show;
    if (!show) selecting = false;
    if (controlsChanged) refreshControls();
    redraw();
    requestDrawing();
  }

  add.addEventListener('click', () => {
    selecting = !selecting;
    refreshControls();
    if (selecting) setTopView();
    redraw();
  });
  select.addEventListener('change', () => { selectRegion(select.value); save(); });
  remove.addEventListener('click', () => {
    regions = regions.filter(region => region.id !== active);
    selectRegion(regions.at(-1)?.id);
    save();
  });
  for (const [field, input] of [['top', top], ['depth', depth], ['style', style], ['mode', mode], ['axis', axis], ['sectionHeight', heightInput]]) {
    input.addEventListener('input', () => {
      const numeric = input.type === 'number';
      const value = numeric ? input.valueAsNumber : input.value;
      if (numeric && (!Number.isFinite(value) || !input.validity.valid)) return;
      const region = current();
      if (!region) return;
      region[field] = value;
      if (field === 'mode') {
        if (value === 'section') region.sectionHeight ??= Math.max(.1, region.depth);
        refreshControls();
      }
      save();
      redraw();
      requestDrawing();
    });
  }

  overlay.addEventListener('pointerdown', event => {
    if (event.button !== 0 || drag) return;
    const group = event.target.closest('[data-region]');
    const region = regions.find(region => region.id === group?.dataset.region);
    const [minZ, maxZ] = viewer.heightRange();
    const z = selecting ? Math.ceil(maxZ) : region?.top;
    if (z === undefined) return;
    const point = viewer.planePoint(event.clientX, event.clientY, z);
    if (!point) return;
    if (selecting) {
      const next = {id:crypto.randomUUID(), name:`Region ${regions.length+1}`, x:point[0], y:point[1],
        width:0, height:0, top:z, depth:Math.max(1, z-Math.floor(minZ)), style:current()?.style ?? 'gost'};
      regions.push(next);
      selecting = false;
      drag = {point, start: {...next}, corner: 2, drawing: true};
      selectRegion(next.id);
    } else if (region) {
      const corner = event.target.getAttribute('data-corner');
      drag = {point, start: {...region}, corner: corner === null ? null : Number(corner)};
      if (region.id !== active) selectRegion(region.id);
    }
    if (!drag) return;
    overlay.setPointerCapture(event.pointerId);
    event.preventDefault();
  });
  overlay.addEventListener('pointermove', event => {
    if (!drag) return;
    const {point, start, corner, drawing} = drag;
    const next = viewer.planePoint(event.clientX, event.clientY, start.top);
    if (!next) return;
    const region = current();
    if (corner === null) {
      region.x = start.x + next[0] - point[0];
      region.y = start.y + next[1] - point[1];
    } else {
      const fixed = [corner === 0 || corner === 3 ? start.x+start.width : start.x,
        corner === 0 || corner === 1 ? start.y+start.height : start.y];
      const moved = drawing ? next : next.map((value, axis) => {
        const edge = axis === 0 ? start.x : start.y, span = axis === 0 ? start.width : start.height;
        return value-point[axis] + (fixed[axis] === edge ? edge+span : edge);
      });
      region.x = Math.min(fixed[0], moved[0]);
      region.y = Math.min(fixed[1], moved[1]);
      region.width = Math.abs(fixed[0]-moved[0]);
      region.height = Math.abs(fixed[1]-moved[1]);
    }
    redraw();
    requestDrawing();
  });
  function finish() {
    if (!drag) return;
    drag = undefined;
    const region = current();
    if (region.width < 0.1 || region.height < 0.1) remove.click();
    else save();
  }
  overlay.addEventListener('pointerup', finish);
  overlay.addEventListener('pointercancel', finish);
  overlay.addEventListener('lostpointercapture', finish);

  return {redraw, updateProject};
}

