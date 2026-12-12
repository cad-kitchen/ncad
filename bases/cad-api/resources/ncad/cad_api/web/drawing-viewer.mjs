import {t} from './i18n.mjs';
const svgNS = 'http://www.w3.org/2000/svg';
const strokeSize = 6; // Segment endpoints, marker diameter and line weight.
const strokeBytes = strokeSize * Float32Array.BYTES_PER_ELEMENT;
const baseStrokeWidthMm = 0.18;
const minMarkerRadius = width => 1.5 + width * .5;

function svgNode(tag, attributes) {
  const node = document.createElementNS(svgNS, tag);
  for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
  return node;
}

function textAttributes(style, width, x, y, angle = 0) {
  const family = style['font-family'];
  return {'font-family': family === 'Arial Narrow' ? 'Arial Narrow, Liberation Sans Narrow' : family,
    textLength: width, lengthAdjust: 'spacingAndGlyphs',
    transform: `translate(${x} ${y}) rotate(${angle}) scale(${style['text-width-factor']} 1)`};
}

function graphicNode(g, style) {
  const attrs = g['annotation-id'] ? {'data-annotation-id': g['annotation-id']} : {};
  if (g.kind === 'text') {
    const node = svgNode('text', {...attrs, ...textAttributes(style, g['natural-width-mm'], ...g.at, g['rotation-deg']),
      'dominant-baseline': g.baseline ?? 'alphabetic',
      'text-anchor': g['text-anchor'], 'font-size': style['text-height-mm'], fill: 'currentColor'});
    node.textContent = g.text;
    return node;
  }
  const paint = g['filled?'] ? {fill: 'currentColor', stroke: 'none'}
    : {stroke: 'currentColor', 'stroke-width': g['stroke-width-mm'] ?? baseStrokeWidthMm, fill: 'none'};
  if (g.kind === 'circle') {
    const [cx, cy] = g.center;
    return svgNode('circle', {...attrs, cx, cy, r: g['radius-mm'], ...paint});
  }
  return svgNode(g.kind === 'polygon' ? 'polygon' : 'polyline',
    {...attrs, ...paint, points: g.points.map(p => p.join(',')).join(' ')});
}

function strokeProgram(gl) {
  const program = gl.createProgram();
  const sources = [[gl.VERTEX_SHADER, `#version 300 es
    in vec2 corner;
    in vec4 ends;
    in vec2 strokeData;
    uniform vec2 viewport, pan;
    uniform float scale, width, markerRadius;
    out vec2 markerPoint;
    flat out float marker;
    void main() {
      vec2 a = ends.xy * scale + pan;
      vec2 b = ends.zw * scale + pan;
      vec2 direction = b - a;
      vec2 normal = vec2(-direction.y, direction.x) / max(length(direction), 0.0001);
      marker = strokeData.x;
      markerPoint = vec2(corner.x - 0.5, corner.y) * 2.0;
      vec2 point = marker > 0.0
        ? a + markerPoint * max(markerRadius, marker * scale * 0.5)
        : mix(a, b, corner.x) + normal * (corner.y * width * strokeData.y);
      gl_Position = vec4(point.x / viewport.x * 2.0 - 1.0, 1.0 - point.y / viewport.y * 2.0, 0.0, 1.0);
    }`], [gl.FRAGMENT_SHADER, `#version 300 es
    precision highp float;
    in vec2 markerPoint;
    flat in float marker;
    out vec4 outputColor;
    void main() {
      if (marker > 0.0 && dot(markerPoint, markerPoint) > 1.0) discard;
      outputColor = vec4(0.0, 0.0, 0.0, 1.0);
    }`]];
  try {
    for (const [type, source] of sources) {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      const error = gl.getShaderParameter(shader, gl.COMPILE_STATUS) ? null : gl.getShaderInfoLog(shader);
      if (!error) gl.attachShader(program, shader);
      gl.deleteShader(shader);
      if (error) throw Error(error);
    }
    gl.linkProgram(program);
    if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw Error(gl.getProgramInfoLog(program));
    return program;
  } catch (error) {
    gl.deleteProgram(program);
    throw error;
  }
}

export function createDrawingViewer({viewport, canvas, sheet, annotations, onSelect, onError}) {
  const gl = canvas.getContext('webgl2', {antialias: true, depth: false, alpha: true});
  if (!gl) throw Error(t('The drawing requires WebGL 2.'));
  const program = strokeProgram(gl);
  const buffer = gl.createBuffer();
  const quad = gl.createBuffer();
  const corner = gl.getAttribLocation(program, 'corner');
  gl.bindBuffer(gl.ARRAY_BUFFER, quad);
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([0, -.5, 0, .5, 1, -.5, 1, .5]), gl.STATIC_DRAW);
  gl.enableVertexAttribArray(corner);
  gl.vertexAttribPointer(corner, 2, gl.FLOAT, false, 0, 0);
  const ends = gl.getAttribLocation(program, 'ends');
  const strokeData = gl.getAttribLocation(program, 'strokeData');
  const uniforms = Object.fromEntries(['viewport', 'pan', 'scale', 'width', 'markerRadius']
    .map(name => [name, gl.getUniformLocation(program, name)]));
  let positions = new Float32Array(), pickablePaths = [], bounds, region;
  let scale = 1, pan = [0, 0], size = [0, 0], autoFit = true;
  let hovered, selected, drag, frame = 0, lost = false, denominator;

  function drawStrokes(start, count, width) {
    if (!count) return;
    const offset = start * strokeBytes;
    gl.vertexAttribPointer(ends, 4, gl.FLOAT, false, strokeBytes, offset);
    gl.vertexAttribPointer(strokeData, 2, gl.FLOAT, false, strokeBytes, offset + 16);
    gl.uniform1f(uniforms.width, width);
    gl.uniform1f(uniforms.markerRadius, minMarkerRadius(width));
    gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, 4, count);
  }

  function render() {
    frame = 0;
    if (lost) return;
    const [w, h] = size;
    if (!w || !h) return;
    const ratio = Math.min(devicePixelRatio || 1, 2);
    const width = Math.round(w * ratio), height = Math.round(h * ratio);
    if (canvas.width !== width || canvas.height !== height) {
      canvas.width = width;
      canvas.height = height;
    }
    gl.viewport(0, 0, width, height);
    gl.clearColor(0, 0, 0, 0);
    gl.clear(gl.COLOR_BUFFER_BIT);
    gl.useProgram(program);
    gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
    for (const attribute of [ends, strokeData]) {
      gl.enableVertexAttribArray(attribute);
      gl.vertexAttribDivisor(attribute, 1);
    }
    gl.uniform2f(uniforms.viewport, w, h);
    gl.uniform2fv(uniforms.pan, pan);
    gl.uniform1f(uniforms.scale, scale);
    drawStrokes(0, positions.length / 4, 1);
    if (hovered && hovered !== selected) drawStrokes(hovered.start, hovered.count, 2);
    if (selected) for (const path of pickablePaths) {
      if (path['mesh-id'] === selected['mesh-id'] && path['instance-index'] === selected['instance-index']) {
        drawStrokes(path.start, path.count, 2.5);
      }
    }
    const viewBox = `${-pan[0] / scale} ${-pan[1] / scale} ${w / scale} ${h / scale}`;
    sheet.setAttribute('viewBox', viewBox);
    annotations.setAttribute('viewBox', viewBox);
  }

  function schedule() {
    if (!frame) frame = requestAnimationFrame(render);
  }

  function fitScale() {
    return Math.min(size[0] / bounds[2], size[1] / bounds[3]);
  }

  function fit() {
    autoFit = true;
    if (!bounds || !size[0] || !size[1]) return;
    const [x, y, w, h] = bounds;
    scale = fitScale();
    pan = [size[0] / 2 - (x + w / 2) * scale, size[1] / 2 - (y + h / 2) * scale];
    schedule();
  }

  function resize() {
    const previous = size;
    const {width, height} = viewport.getBoundingClientRect();
    if (!width || !height) return;
    size = [width, height];
    if (autoFit) fit();
    else {
      pan = pan.map((value, axis) => value + (size[axis] - previous[axis]) / 2);
      schedule();
    }
  }

  function select(path, notify = true) {
    if (path === selected) return;
    selected = path;
    if (notify) onSelect(path);
    schedule();
  }

  function setDrawing(drawing, regionId) {
    if (lost) throw Error(t('The drawing lost its WebGL context. Reload the page.'));
    bounds = drawing.bounds;
    positions = new Float32Array(drawing.positions);
    const strokes = new Float32Array(positions.length / 4 * strokeSize);
    pickablePaths = [];
    for (const path of drawing.paths) {
      let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
      const weight = (path['stroke-width-mm'] ?? baseStrokeWidthMm) / baseStrokeWidthMm;
      for (let segment = path.start; segment < path.start + path.count; segment++) {
        const i = segment * 4;
        const ax = positions[i], ay = positions[i + 1], bx = positions[i + 2], by = positions[i + 3];
        strokes.set([ax, ay, bx, by], segment * strokeSize);
        strokes[segment * strokeSize + 4] = path['marker-diameter'] ?? 0;
        strokes[segment * strokeSize + 5] = weight;
        minX = Math.min(minX, ax, bx); minY = Math.min(minY, ay, by);
        maxX = Math.max(maxX, ax, bx); maxY = Math.max(maxY, ay, by);
      }
      if (path['mesh-id'] != null && path.id != null) pickablePaths.push({...path, minX, minY, maxX, maxY});
    }
    pickablePaths.reverse(); // Try the strokes drawn on top first when their projections coincide.
    gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
    gl.bufferData(gl.ARRAY_BUFFER, strokes, gl.STATIC_DRAW);
    if (gl.getError() !== gl.NO_ERROR) throw Error(t('Could not upload drawing geometry to the GPU.'));
    const [x, y, width, height] = drawing.sheet;
    sheet.replaceChildren(svgNode('rect', {x, y, width, height}));
    annotations.replaceChildren(...drawing.graphics.map(g => graphicNode(g, drawing['paper-style'])));
    clearSelection();
    if (region !== regionId) autoFit = true;
    else if (denominator && denominator !== drawing.scale && size.every(n => n > 0)) {
      // Preserve paper zoom and the model point at the viewport centre.
      const ratio = denominator / drawing.scale;
      pan = pan.map((v, axis) => size[axis] / 2 + (v - size[axis] / 2) * ratio);
      autoFit = false;
    }
    denominator = drawing.scale;
    region = regionId;
    resize();
    schedule();
  }

  function localPoint(event) {
    const {left, top} = viewport.getBoundingClientRect();
    return [event.clientX - left, event.clientY - top];
  }

  function pathAt([px, py]) {
    const x = (px - pan[0]) / scale, y = (py - pan[1]) / scale;
    const tolerance = 5 / scale;
    let distance2 = Infinity, bestPriority = -Infinity, nearest;
    for (const path of pickablePaths) {
      const markerRadius = path['marker-diameter'] ? Math.max(minMarkerRadius(1) / scale, path['marker-diameter'] / 2) : 0;
      const hitRadius = Math.max(tolerance, markerRadius);
      if (x < path.minX - hitRadius || x > path.maxX + hitRadius || y < path.minY - hitRadius || y > path.maxY + hitRadius) continue;
      for (let i = path.start * 4; i < (path.start + path.count) * 4; i += 4) {
        const ax = positions[i], ay = positions[i + 1];
        const dx = positions[i + 2] - ax, dy = positions[i + 3] - ay;
        const t = Math.min(1, Math.max(0, ((x - ax) * dx + (y - ay) * dy) / (dx * dx + dy * dy || 1)));
        const hit2 = (x - ax - dx * t) ** 2 + (y - ay - dy * t) ** 2;
        if (hit2 > hitRadius ** 2) continue;
        const onMarker = markerRadius > 0 && hit2 <= markerRadius ** 2;
        const priority = onMarker ? Infinity : (path['pick-priority'] ?? 0);
        if (priority < bestPriority || (priority === bestPriority && hit2 >= distance2)) continue;
        distance2 = hit2;
        bestPriority = priority;
        nearest = path;
      }
    }
    return nearest;
  }

  function hover(path) {
    if (hovered === path) return;
    hovered = path;
    viewport.classList.toggle('drawing-pickable', Boolean(path));
    schedule();
  }

  function clearSelection(notify = true) {
    hover(undefined);
    select(undefined, notify);
  }

  function zoomAt(point, factor) {
    if (!bounds) return;
    const base = fitScale();
    const next = Math.max(base * .25, Math.min(base * 100, scale * factor));
    pan = pan.map((value, axis) => point[axis] + (value - point[axis]) * next / scale);
    scale = next;
    autoFit = false;
    hover(undefined);
    schedule();
  }

  viewport.addEventListener('pointerdown', event => {
    if (event.button !== 0 || drag || !bounds) return;
    drag = {id: event.pointerId, start: localPoint(event), pan, moved: false};
    viewport.setPointerCapture(event.pointerId);
    viewport.focus({preventScroll: true});
  });
  viewport.addEventListener('pointermove', event => {
    const point = localPoint(event);
    if (!drag) { hover(pathAt(point)); return; }
    if (drag.id !== event.pointerId) return;
    const dx = point[0] - drag.start[0], dy = point[1] - drag.start[1];
    if (!drag.moved && Math.hypot(dx, dy) < 4) return;
    drag.moved = true;
    viewport.classList.add('drawing-panning');
    autoFit = false;
    pan = [drag.pan[0] + dx, drag.pan[1] + dy];
    hover(undefined);
    schedule();
  });
  function finish(event) {
    if (drag?.id !== event.pointerId) return;
    if (event.type === 'pointerup' && !drag.moved) select(pathAt(localPoint(event)));
    drag = undefined;
    viewport.classList.remove('drawing-panning');
  }
  for (const event of ['pointerup', 'pointercancel', 'lostpointercapture']) viewport.addEventListener(event, finish);
  viewport.addEventListener('pointerleave', () => hover(undefined));
  viewport.addEventListener('wheel', event => {
    if (!bounds) return;
    event.preventDefault();
    const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? size[1] : 1;
    const delta = Math.max(-500, Math.min(500, event.deltaY * unit));
    zoomAt(localPoint(event), Math.exp(-delta * .0015));
  }, {passive: false});
  viewport.addEventListener('keydown', event => {
    if (!bounds) return;
    const offset = {ArrowLeft: [32, 0], ArrowRight: [-32, 0], ArrowUp: [0, 32], ArrowDown: [0, -32]}[event.key];
    if (offset) {
      autoFit = false;
      pan = pan.map((value, axis) => value + offset[axis]);
      hover(undefined);
      schedule();
    } else if (event.key === 'Home') fit();
    else if (event.key === 'Escape') clearSelection();
    else if (['+', '=', '-'].includes(event.key)) zoomAt(size.map(value => value / 2), event.key === '-' ? 1 / 1.25 : 1.25);
    else return;
    event.preventDefault();
  });
  canvas.addEventListener('webglcontextlost', event => {
    event.preventDefault();
    lost = true;
    clearSelection();
    onError(t('The drawing lost its WebGL context. Reload the page.'));
  });
  new ResizeObserver(resize).observe(viewport);
  return {setDrawing, clearSelection, fit};
}
