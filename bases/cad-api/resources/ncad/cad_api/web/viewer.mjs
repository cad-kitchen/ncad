import {t} from './i18n.mjs';
import {WebGLRenderer} from './vendor/three.mjs';
import {cameraForFrame, clippingPlanes, createScene, setSceneMeshes, styleScene} from './viewer-scene.mjs';
import { dot, orbitOffset, orientationPath, panForZoom, perspectiveWeight, pointAtDepth, projectPoint as project,
  projectionDepth, screenRay, viewAxes, viewPoint, views } from './viewer-camera.mjs';
import { pickSurface } from './viewer-picking.mjs';
import { axisCoordinate } from './viewer-clip.mjs';

const orientationDuration = 320;

export function createViewer(canvas, gizmo, pivotMarker, onError, {onViewChange, onPick} = {}) {
  let renderer;
  try {
    renderer = new WebGLRenderer({canvas, alpha: true, antialias: true});
  } catch {
    throw Error(t('WebGL 2 is unavailable. Enable hardware acceleration in your browser and reload the page.'));
  }
  const scene = createScene();
  let sceneCamera, appearanceChanged = false;
  let colors = new Map();
  let bodies = [], span = 1, [yaw, pitch] = views.iso, zoom = 1.2, pan = [0, 0];
  let viewOffset = [0, 0, 0], orbitDepth = 0, projection = 'ortho', orbitMode = 'cursor';
  let objectMaterials = new Map(), groupOpacity = new Map();
  let materials = new Map(), selection = new Map(), hidden = new Map();
  let defaultColor = [252/255,252/255,247/255], defaultOpacity = 1;
  let origin = [0,0,0], worldMin = [0,0,0], worldMax = [0,0,0], autoFit = true;
  let focusBox = null;
  let wireframe = false, frame = 0, lost = false, drag = null;
  let orientation = null;
  let keyboardPivot, lastPointer, keyTime, shiftHeld = false;
  const held = new Set();
  const marker = pivotMarker.firstElementChild;

  function updateAppearance() {
    appearanceChanged = true;
    schedule();
  }

  function setGroupColors(next) {
    colors = next;
    updateAppearance();
  }

  function cameraFrame() {
    const width = Math.max(1, canvas.clientWidth), height = Math.max(1, canvas.clientHeight);
    const axes = viewAxes(yaw, pitch), eye = axes[2];
    const min = focusBox?.min ?? worldMin, max = focusBox?.max ?? worldMax;
    const middle = min.map((value, axis) => (value + max[axis]) / 2 - origin[axis]);
    const halfSize = min.map((value, axis) => (max[axis] - value) / 2);
    const middleDepth = dot(eye, middle) + viewOffset[2];
    const radius = dot(eye.map(Math.abs), halfSize) + Math.max(1e-6, span * .01);
    const distance = projection === 'perspective' ? 3.5 * span : 0;
    return {width, height, axes, origin, offset: viewOffset, pan, pixels: zoom * height / span, distance,
      ...projectionDepth(distance, middleDepth - radius, middleDepth + radius)};
  }

  function projectPoint(point) {
    return project(cameraFrame(), point);
  }

  function planePoint(clientX, clientY, z) {
    if (!canvas.clientHeight) return null;
    const {left, top} = canvas.getBoundingClientRect();
    const {origin: start, direction} = screenRay(cameraFrame(), [clientX - left, clientY - top]);
    if (Math.abs(direction[2]) < .08) return null;
    const t = (z - start[2]) / direction[2];
    return [start[0] + direction[0] * t, start[1] + direction[1] * t];
  }

  function dragAxis(clientX, clientY, point, axis, sign) {
    const camera = cameraFrame();
    const {left, top} = canvas.getBoundingClientRect();
    const coordinate = (x, y) => axisCoordinate(screenRay(camera, [x - left, y - top]), point, axis);
    const start = coordinate(clientX, clientY);
    // When looking straight along a face normal its axis has no screen length.
    // Use vertical motion instead, so both faces remain editable even in plan.
    if (start === null) {
      const units = perspectiveWeight(camera.distance, viewPoint(camera, point)[2]) / camera.pixels;
      return (_x, y) => (clientY - y) * units * sign;
    }
    return (x, y) => (coordinate(x, y) ?? start) - start;
  }

  function updateMaterials() {
    materials = new Map(objectMaterials);
    for (const body of bodies) {
      const group = groupOpacity.get(body.id);
      if (!group?.size) continue;
      const manual = objectMaterials.get(body.id);
      const first = group.values().next().value;
      if (!body.instances || (group.size === body.instanceCount && [...group.values()].every(alpha => alpha === first))) {
        materials.set(body.id, {opacity:first, ...manual});
      } else {
        const instanceOpacity = new Map();
        for (const [index, alpha] of group) instanceOpacity.set(body.instanceIds?.[index] ?? index, alpha);
        for (const [id, alpha] of manual?.instanceOpacity ?? []) instanceOpacity.set(id, alpha);
        materials.set(body.id, {...manual, instanceOpacity});
      }
    }
    updateAppearance();
  }

  function render(now) {
    frame = 0;
    if (lost) return;
    if (orientation) {
      const {path, pivot, started} = orientation;
      const progress = (now - started) / orientationDuration;
      const [nextYaw, nextPitch] = path(progress);
      turn(nextYaw, nextPitch, pivot);
      if (progress >= 1) orientation = null;
    }
    stepKeyboard(now);
    const camera = cameraFrame();
    const ratio = Math.min(devicePixelRatio || 1, 2);
    const {width: w, height: h, axes: [right, up]} = camera;
    const width = Math.round(w * ratio), height = Math.round(h * ratio);
    if (canvas.width !== width || canvas.height !== height) renderer.setSize(width, height, false);
    if (appearanceChanged) {
      styleScene(scene, bodies, origin, {materials, selection, hidden, colors, defaultColor, defaultOpacity, wireframe});
      appearanceChanged = false;
    }
    sceneCamera = cameraForFrame(camera, sceneCamera);
    renderer.render(scene, sceneCamera);
    gizmo.innerHTML = ['X','Y','Z'].map((label,k) => {
      const x = 50+30*right[k], y = 50-30*up[k];
      return `<line x1="50" y1="50" x2="${x}" y2="${y}" stroke="currentColor"/><text x="${x+4}" y="${y-4}" fill="currentColor">${label}</text>`;
    }).join('');
    canvas.dataset.rendered = String(bodies.length > 0);
    const pivot = marker && (drag?.pivot ?? keyboardPivot);
    pivotMarker.toggleAttribute('hidden', !pivot);
    if (pivot) {
      const [x, y] = project(camera, pivot.point);
      pivotMarker.setAttribute('viewBox', `0 0 ${w} ${h}`);
      pivotMarker.dataset.source = pivot.source;
      marker.setAttribute('transform', `translate(${x} ${y})`);
    }
    onViewChange?.(yaw, pitch);
    if (orientation || held.size) schedule();
  }
  const schedule = () => { if (!frame) frame = requestAnimationFrame(render); };
  function fit() {
    cancelControls();
    autoFit = true;
    pan = [0, 0];
    orbitDepth = 0;
    const axes = viewAxes(yaw, pitch);
    const min = focusBox?.min ?? worldMin, max = focusBox?.max ?? worldMax;
    const size = max.map((value, axis) => value - min[axis]);
    span = bodies.length ? Math.max(1e-6, Math.hypot(...size)) : 1;
    const middle = min.map((value, axis) => (value + max[axis]) / 2 - origin[axis]);
    viewOffset = axes.map(basis => -dot(middle, basis));
    const width = canvas.clientWidth, height = canvas.clientHeight;
    if (width && height) {
      const [w, h, z] = axes.map(basis => dot(basis.map(Math.abs), size));
      const distance = projection === 'perspective' ? 3.5 * span : 0;
      const weight = Math.max(.5, perspectiveWeight(distance, z / 2));
      zoom = clampZoom(bodies.length ? .84 * span * weight / Math.max(w * height / width, h, 1e-6) : 1);
    }
    schedule();
  }

  function setMeshes(meshes, refit = true, keepFrame = false) {
    if (lost) throw Error(t('The 3D viewer lost its WebGL context. Reload the page.'));
    const {bodies: next, origin: nextOrigin, min, max} = setSceneMeshes(scene, bodies, meshes, keepFrame ? origin : null);
    if (!refit && bodies.length && next.length) {
      const shift = nextOrigin.map((value, axis) => value - origin[axis]);
      viewOffset = viewAxes(yaw, pitch).map((basis, axis) => viewOffset[axis] + dot(shift, basis));
    }
    bodies = next;
    groupOpacity = new Map();
    colors = new Map();
    hidden = new Map();
    updateMaterials();
    cancelControls();
    origin = nextOrigin;
    worldMin = min;
    worldMax = max;
    renderer.clippingPlanes = clippingPlanes(focusBox, origin);
    if (!keepFrame && !refit) {
      const nextSpan = bodies.length ? Math.max(1e-6, Math.hypot(...max.map((v, k) => v - min[k]))) : 1;
      zoom = clampZoom(zoom * nextSpan / span);
      span = nextSpan;
    }
    canvas.dataset.vertices = bodies.reduce((total, body) => total + body.vertexCount * body.instanceCount, 0);
    canvas.dataset.triangles = bodies.reduce((total, body) => total + body.triangleCount * body.instanceCount, 0);
    if (refit) fit();
    else schedule();
  }

  function clampZoom(value) { return Math.max(.01, Math.min(1000, value)); }
  const screenCenter = ({width, height}) => [width / 2, height / 2];
  const inViewport = ({width, height}, [x, y] = [-1, -1]) => x >= 0 && x <= width && y >= 0 && y <= height;

  function pointerPosition(event) {
    const {left, top} = canvas.getBoundingClientRect();
    return [event.clientX - left, event.clientY - top];
  }

  function pickPivot(camera, pixel) {
    const hit = pickAt(camera, pixel);
    if (hit) {
      orbitDepth = viewPoint(camera, hit.point)[2];
      return {...hit, source: 'surface'};
    }
    const depth = Math.min(camera.front, Math.max(camera.back, orbitDepth));
    return {point: pointAtDepth(camera, pixel, depth), source: 'plane'};
  }

  function pickAt(camera, pixel) {
    return pickSurface(bodies, materials, screenRay(camera, pixel), hidden, {camera, pixel, radius:4}, defaultOpacity, focusBox);
  }

  function beginOrbit(pixel) {
    const camera = cameraFrame();
    return pickPivot(camera, orbitMode === 'screen' || !inViewport(camera, pixel) ? screenCenter(camera) : pixel);
  }

  function turn(nextYaw, nextPitch, pivot) {
    const before = viewAxes(yaw, pitch);
    yaw = nextYaw;
    pitch = Math.max(-Math.PI / 2, Math.min(Math.PI / 2, nextPitch));
    viewOffset = orbitOffset(before, viewAxes(yaw, pitch), viewOffset, origin, pivot.point);
    autoFit = false;
  }

  function movePan(dx, dy) {
    pan = [pan[0] + 2 * dx / Math.max(1, canvas.clientWidth), pan[1] - 2 * dy / Math.max(1, canvas.clientHeight)];
    autoFit = false;
  }

  function zoomAt(pixel, factor) {
    const {width, height} = cameraFrame();
    const next = clampZoom(zoom * factor);
    pan = panForZoom(pan, pixel, width, height, next / zoom);
    zoom = next;
    autoFit = false;
  }

  function orientCamera(angles, refit = false) {
    cancelControls();
    if (refit) {
      [yaw, pitch] = angles;
      fit();
      return;
    }
    const path = orientationPath([yaw, pitch], angles);
    if (!path) {
      schedule();
      return;
    }
    const camera = cameraFrame();
    const pivot = pickPivot(camera, screenCenter(camera));
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      const [nextYaw, nextPitch] = path(1);
      turn(nextYaw, nextPitch, pivot);
    } else {
      autoFit = false;
      orientation = {path, pivot, started: performance.now()};
    }
    schedule();
  }

  function setView(view, refit = false) {
    orientCamera(views[view], refit);
  }

  function setProjection(value) {
    if (value === projection) return;
    cancelControls();
    const before = cameraFrame();
    const pixel = screenCenter(before);
    const pivot = pickPivot(before, pixel).point;
    const depth = viewPoint(before, pivot)[2];
    projection = value;
    const next = cameraFrame();
    const oldWeight = Math.max(.0005, perspectiveWeight(before.distance, depth));
    const newWeight = Math.max(.0005, perspectiveWeight(next.distance, depth));
    zoom = clampZoom(zoom * newWeight / oldWeight);
    const [x, y] = project(cameraFrame(), pivot);
    movePan(pixel[0] - x, pixel[1] - y);
    schedule();
  }

  function clearKeys() {
    held.clear();
    keyboardPivot = undefined;
    shiftHeld = false;
    keyTime = undefined;
  }

  function cancelControls() {
    orientation = null;
    clearKeys();
    const previous = drag;
    drag = null;
    if (previous && canvas.hasPointerCapture(previous.id)) canvas.releasePointerCapture(previous.id);
  }

  function pointerDown(event) {
    if (event.button < 0 || event.button > 2 || !bodies.length || drag) return;
    const pixel = pointerPosition(event);
    const panOnly = event.button !== 0;
    clearKeys();
    lastPointer = pixel;
    drag = {id: event.pointerId, panOnly, pixel, clickPending: Boolean(onPick && !panOnly && !event.shiftKey),
      pivot: panOnly || event.shiftKey ? undefined : beginOrbit(pixel)};
    canvas.setPointerCapture(event.pointerId);
    canvas.focus({preventScroll: true});
    event.preventDefault();
    schedule();
  }

  function pointerMove(event) {
    const pixel = pointerPosition(event);
    lastPointer = pixel;
    if (drag?.id !== event.pointerId) return;
    const [dx, dy] = pixel.map((value, axis) => value - drag.pixel[axis]);
    if (drag.clickPending && !event.shiftKey && Math.hypot(dx, dy) < 4) return;
    drag.clickPending = false;
    if (drag.panOnly || event.shiftKey) {
      drag.pivot = undefined;
      movePan(dx, dy);
    } else {
      drag.pivot ??= beginOrbit(drag.pixel);
      turn(yaw + dx * .006, pitch - dy * .006, drag.pivot);
    }
    drag.pixel = pixel;
    schedule();
  }

  function endDrag(event) {
    if (drag?.id !== event.pointerId) return;
    const previous = drag;
    drag = null;
    if (event.type === 'pointerup' && previous.clickPending && !event.shiftKey) {
      const camera = cameraFrame();
      const pixel = pointerPosition(event);
      if (inViewport(camera, pixel) && Math.hypot(pixel[0] - previous.pixel[0], pixel[1] - previous.pixel[1]) < 4) {
        const hit = orbitMode === 'cursor' ? previous.pivot : pickAt(camera, pixel);
        onPick(hit?.id === undefined ? null : hit);
      }
    }
    schedule();
  }

  function wheel(event) {
    if (!bodies.length) return;
    event.preventDefault();
    orientation = null;
    const pixel = pointerPosition(event);
    const units = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? canvas.clientHeight : 1;
    const delta = Math.max(-600, Math.min(600, event.deltaY * units));
    lastPointer = pixel;
    zoomAt(pixel, Math.exp(-delta * .0015));
    schedule();
  }

  const stepX = {KeyA: 1, KeyD: -1, ArrowLeft: 1, ArrowRight: -1};
  const stepY = {KeyW: 1, KeyS: -1, ArrowUp: 1, ArrowDown: -1};
  const zoomKeys = {Equal: 1, NumpadAdd: 1, Minus: -1, NumpadSubtract: -1};
  const cameraKeys = new Set([...Object.keys(stepX), ...Object.keys(stepY), ...Object.keys(zoomKeys)]);

  function stepKeyboard(now) {
    if (!held.size || !bodies.length) return;
    const dt = Math.max(0, Math.min(.05, (now - keyTime) / 1000));
    keyTime = now;
    let dx = 0, dy = 0, dyaw = 0, dpitch = 0, magnify = 0;
    for (const key of held) {
      if (shiftHeld && key.startsWith('Arrow')) {
        dyaw -= stepX[key] ?? 0;
        dpitch += stepY[key] ?? 0;
      } else {
        dx += stepX[key] ?? 0;
        dy += stepY[key] ?? 0;
        magnify += zoomKeys[key] ?? 0;
      }
    }
    if (dx || dy) movePan(dx * dt * 350, dy * dt * 350);
    if (dyaw || dpitch) {
      keyboardPivot ??= beginOrbit(lastPointer);
      turn(yaw + dyaw * dt, pitch + dpitch * dt, keyboardPivot);
    } else keyboardPivot = undefined;
    if (magnify) {
      const camera = cameraFrame();
      zoomAt(inViewport(camera, lastPointer) ? lastPointer : screenCenter(camera), Math.exp(magnify * dt * 1.6));
    }
  }

  function keyDown(event) {
    if (event.ctrlKey || event.metaKey || event.altKey || drag || !bodies.length) return;
    if (['Digit0', 'Numpad0', 'Home'].includes(event.code)) {
      event.preventDefault();
      if (!event.repeat) fit();
      return;
    }
    shiftHeld = event.shiftKey;
    if (!cameraKeys.has(event.code)) return;
    event.preventDefault();
    if (held.has(event.code)) return;
    orientation = null;
    held.add(event.code);
    const now = performance.now();
    keyTime = now - 16;
    stepKeyboard(now);
    schedule();
  }

  function keyUp(event) {
    shiftHeld = event.shiftKey;
    held.delete(event.code);
    if (!shiftHeld || ![...held].some(key => key.startsWith('Arrow'))) {
      keyboardPivot = undefined;
      schedule();
    }
  }

  function resetInput() {
    cancelControls();
    lastPointer = undefined;
    schedule();
  }

  const input = new AbortController();
  const signal = input.signal;
  // The drawing and section-box handles may capture the pointer instead of the canvas.
  canvas.parentElement?.addEventListener('pointerdown', () => { orientation = null; }, {capture: true, signal});
  canvas.addEventListener('pointerdown', pointerDown, {signal});
  canvas.addEventListener('pointermove', pointerMove, {signal});
  for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) canvas.addEventListener(type, endDrag, {signal});
  canvas.addEventListener('pointerleave', () => { if (!drag) lastPointer = undefined; }, {signal});
  canvas.addEventListener('contextmenu', event => event.preventDefault(), {signal});
  canvas.addEventListener('wheel', wheel, {passive: false, signal});
  canvas.addEventListener('keydown', keyDown, {signal});
  canvas.addEventListener('keyup', keyUp, {signal});
  canvas.addEventListener('blur', resetInput, {signal});
  window.addEventListener('blur', resetInput, {signal});
  document.addEventListener('visibilitychange', () => { if (document.hidden) resetInput(); }, {signal});
  canvas.addEventListener('webglcontextlost', event => {
    event.preventDefault();
    lost = true;
    cancelControls();
    pivotMarker.setAttribute('hidden', '');
    onError(t('The 3D viewer lost its WebGL context. Reload the page.'));
  }, {signal});
  const observer = new ResizeObserver(() => autoFit ? fit() : schedule());
  observer.observe(canvas);
  schedule();
  return {
    setMeshes, setGroupColors, setView, orientCamera, setProjection, fit, projectPoint, planePoint, dragAxis,
    setFocusBox(box) {
      focusBox = box;
      renderer.clippingPlanes = clippingPlanes(box, origin);
      schedule();
    },
    setOrbitMode(value) { orbitMode = value; cancelControls(); schedule(); },
    heightRange() { return [worldMin[2], worldMax[2]]; },
    bounds() { return [worldMin, worldMax]; },
    setHidden(next) { hidden = next; updateAppearance(); },
    setDefaultMaterial(color, opacity) {
      defaultColor = [1,3,5].map(offset => Number.parseInt(color.slice(offset, offset + 2), 16) / 255);
      defaultOpacity = opacity;
      updateAppearance();
    },
    setGroupOpacity(next) { groupOpacity = next; updateMaterials(); },
    setMaterials(next) { objectMaterials = next; updateMaterials(); },
    opacityFor(id, instanceId) {
      const material = materials.get(id);
      return material?.instanceOpacity?.get(instanceId) ?? material?.opacity ?? defaultOpacity;
    },
    cameraState() {
      const basis = viewAxes(yaw, pitch);
      const center = origin.map((v,k) => v - basis.reduce((sum, axis, i) => sum + axis[k]*viewOffset[i], 0));
      return {yaw, pitch, pan:[...pan], center, span, zoom, orbitDepth, projection, orbitMode, wireframe};
    },
    restoreCamera(cam) {
      cancelControls();
      ({yaw, pitch, orbitDepth, projection, orbitMode, wireframe} = cam);
      span = cam.span;
      zoom = cam.zoom;
      pan = [...cam.pan];
      viewOffset = viewAxes(yaw,pitch).map(axis => dot(axis, origin.map((v,k) => v-cam.center[k])));
      autoFit = false;
      updateAppearance();
    },
    setSelection(targets) {
      selection = new Map(Object.entries(targets ?? {}));
      updateAppearance();
    },
    setWireframe(value) { wireframe = value; updateAppearance(); },
    dispose() {
      input.abort();
      observer.disconnect();
      cancelAnimationFrame(frame);
      setSceneMeshes(scene, bodies, []);
      renderer.dispose();
    }
  };
}
