import {t} from './i18n.mjs';
// Small indexed WebGL viewer, based on the playground's offline stirrup viewer.
// All geometry comes from the server; lighting, outlines and camera transforms are local.
import { dot, orbitOffset, orientationPath, panForZoom, perspectiveWeight, pointAtDepth, projectPoint as project,
  projectionDepth, screenRay, viewAxes, viewPoint, views } from './viewer-camera.mjs';
import { pickSurface } from './viewer-picking.mjs';
import { axisCoordinate, overlappingBounds } from './viewer-clip.mjs';

const orientationDuration = 320;

export function createViewer(canvas, gizmo, pivotMarker, onError, {onViewChange, onPick} = {}) {
  const gl = canvas.getContext('webgl2', {antialias: true, alpha: true});
  if (!gl) throw Error(t('WebGL 2 is unavailable. Enable hardware acceleration in your browser and reload the page.'));

  function shader(type, source) {
    const value = gl.createShader(type);
    gl.shaderSource(value, source);
    gl.compileShader(value);
    if (!gl.getShaderParameter(value, gl.COMPILE_STATUS)) {
      const error = gl.getShaderInfoLog(value);
      gl.deleteShader(value);
      throw Error(error);
    }
    return value;
  }
  const vertex = shader(gl.VERTEX_SHADER, `#version 300 es
    precision highp float;
    in vec3 position, normal;
    in vec3 instanceX, instanceY, instanceZ, instanceOrigin;
    in float selectionFlag;
    in vec4 instanceTint;
    out vec4 tint;
    uniform vec3 right, up, eye, viewOffset;
    uniform vec2 scale, pan;
    uniform vec2 depthClip;
    uniform float inverseDistance;
    out vec3 n, modelPosition;
    // The flag is constant across the instance. Avoid flat interpolation's geometry shader on ANGLE.
    out float selected;
    void main() {
      tint = instanceTint;
      if (selectionFlag > 1.5) {
        gl_Position = vec4(2.0, 0.0, 0.0, 1.0);
        n = vec3(0.0);
        modelPosition = vec3(0.0);
        selected = 0.0;
        return;
      }
      mat3 basis = mat3(instanceX, instanceY, instanceZ);
      vec3 world = basis*position + instanceOrigin;
      modelPosition = world;
      vec3 view = vec3(dot(world,right), dot(world,up), dot(world,eye)) + viewOffset;
      float w = 1.0 - view.z * inverseDistance;
      gl_Position = vec4(view.xy * scale + pan * w, view.z * depthClip.x + depthClip.y, w);
      n=basis*normal;
      selected = selectionFlag;
    }`);
  const fragment = shader(gl.FRAGMENT_SHADER, `#version 300 es
    precision highp float;
    in vec3 n, modelPosition;
    in float selected;
    in vec4 tint;
    uniform vec3 eye;
    uniform vec3 materialColor;
    uniform float opacity;
    uniform float line;
    uniform bool focusClip;
    uniform vec3 focusMin, focusMax;
    out vec4 outputColor;
    void main() {
      if (focusClip && (any(lessThan(modelPosition, focusMin)) || any(greaterThan(modelPosition, focusMax)))) discard;
      if (selected > 0.5) {
        outputColor = vec4(line > 0.5 ? vec3(0.04, 0.25, 0.61) : vec3(0.12, 0.42, 0.84), opacity);
        return;
      }
      if (line > 0.5) {
        vec3 outline = mix(vec3(0.09), materialColor, 0.15);
        outputColor=vec4(mix(outline, tint.rgb * 0.65, tint.a), opacity);
        return;
      }
      vec3 normal=normalize(n+vec3(0.000001));
      if (dot(normal,eye) < 0.0) normal=-normal;
      float light=clamp(0.52+dot(normal,vec3(-0.5,0.75,0.42))*0.48,0.0,1.0);
      outputColor=vec4(mix(materialColor, tint.rgb, tint.a)*mix(0.825,1.0,light),opacity);
    }`);
  const program = gl.createProgram();
  gl.attachShader(program, vertex); gl.attachShader(program, fragment); gl.linkProgram(program);
  gl.deleteShader(vertex); gl.deleteShader(fragment);
  if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw Error(gl.getProgramInfoLog(program));
  const uniforms = Object.fromEntries(['right','up','eye','viewOffset','scale','pan','depthClip','inverseDistance',
    'line','materialColor','opacity','focusClip','focusMin','focusMax'].map(k => [k, gl.getUniformLocation(program, k)]));
  const instanceAttributes = ['instanceX','instanceY','instanceZ','instanceOrigin'];
  const attributes = Object.fromEntries(['position','normal', ...instanceAttributes].map(k => [k, gl.getAttribLocation(program, k)]));
  const selectionFlag = gl.getAttribLocation(program, 'selectionFlag');
  const selectionBuffer = gl.createBuffer();
  if (!selectionBuffer) throw Error(t('Could not create the selection buffer.'));
  gl.vertexAttribDivisor(selectionFlag, 1);
  let bodies = [], span = 1, [yaw, pitch] = views.iso, zoom = 1.2, pan = [0, 0];
  let viewOffset = [0, 0, 0], orbitDepth = 0, projection = 'ortho', orbitMode = 'cursor';
  let objectMaterials = new Map(), groupOpacity = new Map();
  let materials = new Map(), selection = new Map(), hidden = new Map();
  const selectionOffsets = new Map();
  const tintOffsets = new Map();
  const tintAttribute = gl.getAttribLocation(program, 'instanceTint');
  const tintBuffer = gl.createBuffer();
  if (!tintBuffer) throw Error(t('Could not create the group color buffer.'));
  gl.vertexAttribDivisor(tintAttribute, 1);
  let defaultColor = [252/255,252/255,247/255], defaultOpacity = 1;
  let origin = [0,0,0], worldMin = [0,0,0], worldMax = [0,0,0], autoFit = true;
  let focusBox = null;
  let wireframe = false, frame = 0, lost = false, drag = null;
  let orientation = null;
  let keyboardPivot, lastPointer, keyTime, shiftHeld = false;
  const held = new Set();
  const marker = pivotMarker.firstElementChild;

  function uploadFlags() {
    selectionOffsets.clear();
    if (lost || (!selection.size && !hidden.size)) return;
    const partial = bodies.filter(({id, instanceCount}) => {
      const count = hidden.get(id)?.size ?? 0;
      return count < instanceCount && (count > 0 || Array.isArray(selection.get(id)));
    });
    if (!partial.length) return;
    const flags = new Uint8Array(partial.reduce((sum, body) => sum + body.instanceCount, 0));
    let offset = 0;
    for (const {id, instanceCount} of partial) {
      selectionOffsets.set(id, offset);
      if (selection.get(id) === null) flags.fill(1, offset, offset + instanceCount);
      for (const index of selection.get(id) ?? []) {
        if (Number.isInteger(index) && index >= 0 && index < instanceCount) flags[offset + index] = 1;
      }
      for (const index of hidden.get(id) ?? []) flags[offset + index] = 2;
      offset += instanceCount;
    }
    gl.bindBuffer(gl.ARRAY_BUFFER, selectionBuffer);
    gl.bufferData(gl.ARRAY_BUFFER, flags, gl.DYNAMIC_DRAW);
  }

  function setGroupColors(colors) {
    if (!colors.size && !tintOffsets.size) return;
    tintOffsets.clear();
    if (lost) return;
    let size = 0;
    for (const {id, instanceCount} of bodies) {
      if (!colors.has(id)) continue;
      tintOffsets.set(id, size);
      size += instanceCount * 4;
    }
    const bytes = new Uint8Array(size);
    for (const [id, offset] of tintOffsets) {
      for (const [index, rgb] of colors.get(id)) {
        const i = offset + index * 4;
        bytes[i] = rgb >> 16;
        bytes[i + 1] = rgb >> 8;
        bytes[i + 2] = rgb;
        bytes[i + 3] = 255;
      }
    }
    gl.bindBuffer(gl.ARRAY_BUFFER, tintBuffer);
    gl.bufferData(gl.ARRAY_BUFFER, bytes, gl.DYNAMIC_DRAW);
    schedule();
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

  function drawBody({id, buffers, count, outlineCount, instanceCount}, color, opacity,
                    start = 0, instances = instanceCount) {
    gl.uniform3fv(uniforms.materialColor, color);
    gl.uniform1f(uniforms.opacity, opacity);
    const tintOffset = tintOffsets.get(id);
    if (tintOffset === undefined) {
      gl.disableVertexAttribArray(tintAttribute);
      gl.vertexAttrib4f(tintAttribute, 0, 0, 0, 0);
    } else {
      gl.bindBuffer(gl.ARRAY_BUFFER, tintBuffer);
      gl.enableVertexAttribArray(tintAttribute);
      gl.vertexAttribPointer(tintAttribute, 4, gl.UNSIGNED_BYTE, true, 4, tintOffset + start * 4);
    }
    const offset = selectionOffsets.get(id);
    if (offset === undefined) {
      gl.disableVertexAttribArray(selectionFlag);
      gl.vertexAttrib1f(selectionFlag, selection.get(id) === null ? 1 : 0);
    } else {
      gl.bindBuffer(gl.ARRAY_BUFFER, selectionBuffer);
      gl.enableVertexAttribArray(selectionFlag);
      gl.vertexAttribPointer(selectionFlag, 1, gl.UNSIGNED_BYTE, false, 1, offset + start);
    }
    for (const [index, name] of ['position','normal'].entries()) {
      gl.bindBuffer(gl.ARRAY_BUFFER, buffers[index]);
      gl.enableVertexAttribArray(attributes[name]);
      gl.vertexAttribPointer(attributes[name], 3, gl.FLOAT, false, 0, 0);
    }
    gl.bindBuffer(gl.ARRAY_BUFFER, buffers[5]);
    for (const [index, name] of instanceAttributes.entries()) {
      gl.enableVertexAttribArray(attributes[name]);
      gl.vertexAttribPointer(attributes[name], 3, gl.FLOAT, false, 48, start*48 + index*12);
      gl.vertexAttribDivisor(attributes[name], 1);
    }
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, buffers[2]);
    gl.enable(gl.POLYGON_OFFSET_FILL); gl.polygonOffset(1, 1);
    gl.uniform1f(uniforms.line, 0);
    if (opacity < 1) {
      gl.enable(gl.CULL_FACE);
      gl.cullFace(gl.FRONT);
      gl.drawElementsInstanced(gl.TRIANGLES, count, gl.UNSIGNED_INT, 0, instances);
      gl.cullFace(gl.BACK);
    }
    gl.drawElementsInstanced(gl.TRIANGLES, count, gl.UNSIGNED_INT, 0, instances);
    gl.disable(gl.CULL_FACE);
    gl.disable(gl.POLYGON_OFFSET_FILL);
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, buffers[wireframe ? 4 : 3]);
    gl.uniform1f(uniforms.line, 1);
    gl.drawElementsInstanced(gl.LINES, wireframe ? count*2 : outlineCount, gl.UNSIGNED_INT, 0, instances);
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
    schedule();
  }

  function instanceDepth(body, matrix, eye) {
    const {min, max} = body.localBounds;
    const center = min.map((value, axis) => (value + max[axis]) / 2);
    return dot(eye, origin.map((value, axis) =>
      center[0]*matrix[axis] + center[1]*matrix[axis+3] + center[2]*matrix[axis+6] + matrix[axis+9] - value));
  }

  function drawInstances(body, color, opacity, overrides, eye, translucent) {
    // Both passes use ranges of the original instance buffer and share the mesh.
    let start = 0;
    for (const [index, matrix] of body.instances.entries()) {
      const alpha = overrides.get(body.instanceIds?.[index] ?? index) ?? opacity;
      if (alpha === 1) continue;
      if (start < index) drawBody(body, color, 1, start, index - start);
      if (alpha > 0) {
        translucent.push({body, color, opacity: alpha, depth: instanceDepth(body, matrix, eye), start: index, count: 1});
      }
      start = index + 1;
    }
    if (start < body.instanceCount) drawBody(body, color, 1, start, body.instanceCount - start);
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
    const {width: w, height: h, axes: [right, up, eye], pixels, distance, clip} = camera;
    const width = Math.round(w * ratio), height = Math.round(h * ratio);
    if (canvas.width !== width || canvas.height !== height) { canvas.width = width; canvas.height = height; }
    gl.viewport(0, 0, width, height);
    gl.clearColor(0, 0, 0, 0); gl.clear(gl.COLOR_BUFFER_BIT | gl.DEPTH_BUFFER_BIT);
    if (bodies.length) {
      gl.useProgram(program); gl.enable(gl.DEPTH_TEST); gl.depthFunc(gl.LEQUAL);
      gl.uniform3fv(uniforms.right, right); gl.uniform3fv(uniforms.up, up); gl.uniform3fv(uniforms.eye, eye);
      gl.uniform2f(uniforms.scale, 2 * pixels / w, 2 * pixels / h);
      gl.uniform2fv(uniforms.pan, pan);
      gl.uniform3fv(uniforms.viewOffset, viewOffset);
      gl.uniform2fv(uniforms.depthClip, clip);
      gl.uniform1f(uniforms.inverseDistance, distance ? 1 / distance : 0);
      gl.uniform1i(uniforms.focusClip, Number(Boolean(focusBox)));
      if (focusBox) {
        gl.uniform3fv(uniforms.focusMin, focusBox.min.map((value, axis) => value - origin[axis]));
        gl.uniform3fv(uniforms.focusMax, focusBox.max.map((value, axis) => value - origin[axis]));
      }
      const translucent = [];
      for (const body of bodies) {
        if (hidden.get(body.id)?.size === body.instanceCount) continue;
        if (focusBox && !overlappingBounds(body.bounds, focusBox)) continue;
        const {color = defaultColor, opacity = defaultOpacity, instanceOpacity} = materials.get(body.id) ?? {};
        if (body.instances && instanceOpacity?.size) {
          drawInstances(body, color, opacity, instanceOpacity, eye, translucent);
        } else if (opacity === 1) drawBody(body, color, opacity);
        else if (opacity > 0) {
          translucent.push({body, color, opacity, depth: dot(body.center, eye)});
        }
      }
      if (translucent.length) {
        gl.enable(gl.BLEND);
        gl.blendFuncSeparate(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA, gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
        gl.depthMask(false);
        for (const {body, color, opacity, start, count} of translucent.sort((a, b) => a.depth - b.depth)) {
          drawBody(body, color, opacity, start, count);
        }
        gl.depthMask(true);
        gl.disable(gl.BLEND);
      }
    }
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

  const identity = [1,0,0, 0,1,0, 0,0,1, 0,0,0];

  function packPlacements(instances, origin) {
    const placementData = new Float32Array(12*(instances?.length ?? 1));
    if (instances) {
      instances.forEach((placement, index) => {
        const start = index*12;
        placementData.set(placement, start);
        for (let axis=0; axis<3; axis++) placementData[start+9+axis] = placement[9+axis]-origin[axis];
      });
    } else {
      placementData.set(identity);
    }
    return placementData;
  }

  function uploadBody({id, positions, indices, vertexCount, instances, instanceIds}, origin, center, bounds) {
    // Subtract the Float64 center before converting to the GPU's Float32 coordinates.
    const points = new Float32Array(positions.length), normals = new Float32Array(positions.length);
    const offset = instances ? [0,0,0] : origin;
    for (let i=0; i<points.length; i++) points[i] = positions[i]-offset[i%3];
    const placementData = packPlacements(instances, origin);
    const edges = new Uint32Array(indices.length*2);
    // OCC meshes faces separately. Match coincident vertices to omit flat triangle seams.
    const pointKeys = new Uint32Array(vertexCount);
    const vertices = new Map();
    for (let vertex=0; vertex<vertexCount; vertex++) {
      const i = vertex*3;
      const key = `${points[i]},${points[i+1]},${points[i+2]}`;
      if (!vertices.has(key)) vertices.set(key, vertex);
      pointKeys[vertex] = vertices.get(key);
    }
    const adjacency = new Map();
    const creaseThreshold = Math.cos(Math.PI / 12);
    for (let i=0; i<indices.length; i+=3) {
      const p=indices[i], q=indices[i+1], r=indices[i+2];
      const a=p*3, b=q*3, c=r*3;
      const ux=points[b]-points[a], uy=points[b+1]-points[a+1], uz=points[b+2]-points[a+2];
      const vx=points[c]-points[a], vy=points[c+1]-points[a+1], vz=points[c+2]-points[a+2];
      const nx=uy*vz-uz*vy, ny=uz*vx-ux*vz, nz=ux*vy-uy*vx;
      for (const j of [a,b,c]) { normals[j]+=nx; normals[j+1]+=ny; normals[j+2]+=nz; }
      edges.set([p,q,q,r,r,p], i*2);
      const length = Math.hypot(nx, ny, nz);
      if (length === 0) continue;
      for (const [start,end] of [[p,q],[q,r],[r,p]]) {
        const u = pointKeys[start], v = pointKeys[end];
        const key = `${Math.min(u,v)},${Math.max(u,v)}`;
        const edge = adjacency.get(key);
        if (edge) {
          edge.boundary = false;
          const dot = (edge.nx*nx + edge.ny*ny + edge.nz*nz) / length;
          edge.crease ||= Math.abs(dot) < creaseThreshold;
        } else {
          adjacency.set(key, {start, end, nx:nx/length, ny:ny/length, nz:nz/length, boundary:true, crease:false});
        }
      }
    }
    const outline = new Uint32Array(edges.length);
    let nextOutlineCount = 0;
    for (const edge of adjacency.values()) {
      if (edge.boundary || edge.crease) {
        outline[nextOutlineCount++] = edge.start;
        outline[nextOutlineCount++] = edge.end;
      }
    }
    const buffers = [];
    try {
      const triangles = new Uint32Array(indices.buffer, indices.byteOffset, indices.length);
      const data = [points, normals, triangles, outline.subarray(0, nextOutlineCount), edges, placementData];
      for (const [i, values] of data.entries()) {
        const buffer = gl.createBuffer();
        if (!buffer) throw Error(t('Could not allocate memory for the 3D model.'));
        buffers.push(buffer);
        const target = i<2 || i===5 ? gl.ARRAY_BUFFER : gl.ELEMENT_ARRAY_BUFFER;
        gl.bindBuffer(target,buffer); gl.bufferData(target,values,gl.STATIC_DRAW);
      }
      if (gl.getError() !== gl.NO_ERROR) throw Error(t('Could not upload the mesh to the GPU.'));
    } catch (error) { buffers.forEach(buffer => gl.deleteBuffer(buffer)); throw error; }
    return {id, positions, indices, instances, instanceIds, buffers, center, bounds, localBounds: bounds.localBounds, count: indices.length,
      outlineCount: nextOutlineCount, instanceCount: placementData.length/12};
  }

  function releaseBodies(previous) {
    for (const body of previous) body.buffers.forEach(buffer => gl.deleteBuffer(buffer));
  }

  function worldBounds({positions, instances}) {
    const min = [Infinity,Infinity,Infinity], max = [-Infinity,-Infinity,-Infinity];
    for (let i=0; i<positions.length; i+=3) for (let k=0; k<3; k++) {
      min[k] = Math.min(min[k], positions[i+k]);
      max[k] = Math.max(max[k], positions[i+k]);
    }
    const localBounds = {min, max};
    if (!instances) return {min, max, localBounds};
    const center = min.map((value, axis) => (value+max[axis])/2);
    const extent = min.map((value, axis) => (max[axis]-value)/2);
    const worldMin = [Infinity,Infinity,Infinity], worldMax = [-Infinity,-Infinity,-Infinity];
    for (const transform of instances) for (let i=0; i<3; i++) {
      const x = transform[i], y = transform[i+3], z = transform[i+6];
      const axisCenter = x*center[0] + y*center[1] + z*center[2] + transform[i+9];
      const radius = Math.abs(x)*extent[0] + Math.abs(y)*extent[1] + Math.abs(z)*extent[2];
      worldMin[i] = Math.min(worldMin[i], axisCenter-radius);
      worldMax[i] = Math.max(worldMax[i], axisCenter+radius);
    }
    return {min: worldMin, max: worldMax, localBounds};
  }

  function setMeshes(meshes, refit = true, keepFrame = false) {
    if (lost) throw Error(t('The 3D viewer lost its WebGL context. Reload the page.'));
    const sceneMin = [Infinity,Infinity,Infinity], sceneMax = [-Infinity,-Infinity,-Infinity];
    const active = meshes.filter(mesh => mesh.triangleCount > 0);
    const bodyBounds = active.map(worldBounds);
    const centers = bodyBounds.map(({min,max}) => {
      return min.map((value,axis) => {
        sceneMin[axis] = Math.min(sceneMin[axis], value);
        sceneMax[axis] = Math.max(sceneMax[axis], max[axis]);
        return (value+max[axis])/2;
      });
    });
    const nextOrigin = keepFrame ? origin : active.length ? sceneMin.map((v,k) => (v+sceneMax[k])/2) : [0,0,0];
    const previous = new Map(bodies.map(body => [body.id, body]));
    const retained = new Set();
    const next = [], uploaded = [], placements = [];
    try {
      const sameOrigin = nextOrigin.every((value, axis) => value === origin[axis]);
      active.forEach((mesh, index) => {
        const body = previous.get(mesh.id);
        if (sameOrigin && body?.positions === mesh.positions && body.indices === mesh.indices &&
            Boolean(body.instances) === Boolean(mesh.instances)) {
          retained.add(body);
          if (body.instances === mesh.instances) {
            next.push(body.instanceIds === mesh.instanceIds ? body : {...body, instanceIds: mesh.instanceIds});
          } else {
            const data = packPlacements(mesh.instances, nextOrigin);
            const buffer = gl.createBuffer();
            if (!buffer) throw Error(t('Could not allocate memory for instance placements.'));
            placements.push({previous:body.buffers[5], buffer});
            gl.bindBuffer(gl.ARRAY_BUFFER, buffer);
            gl.bufferData(gl.ARRAY_BUFFER, data, gl.STATIC_DRAW);
            if (gl.getError() !== gl.NO_ERROR) throw Error(t('Could not update the instance placements.'));
            const buffers = body.buffers.slice();
            buffers[5] = buffer;
            const bounds = bodyBounds[index];
            next.push({...body, instances:mesh.instances, instanceIds:mesh.instanceIds, buffers, count:mesh.indices.length,
              center:centers[index].map((v,k) => v-nextOrigin[k]), bounds, localBounds:bounds.localBounds,
              instanceCount:data.length/12});
          }
        } else {
          const fresh = uploadBody(mesh, nextOrigin, centers[index].map((v,k) => v-nextOrigin[k]), bodyBounds[index]);
          uploaded.push(fresh);
          next.push(fresh);
        }
      });
    } catch (error) {
      releaseBodies(uploaded);
      for (const {buffer} of placements) gl.deleteBuffer(buffer);
      throw error;
    }
    for (const {previous} of placements) gl.deleteBuffer(previous);
    releaseBodies(bodies.filter(body => !retained.has(body)));
    if (!refit && bodies.length && next.length) {
      const shift = nextOrigin.map((value, axis) => value - origin[axis]);
      viewOffset = viewAxes(yaw, pitch).map((basis, axis) => viewOffset[axis] + dot(shift, basis));
    }
    bodies = next;
    groupOpacity = new Map();
    updateMaterials();
    setGroupColors(new Map());
    hidden = new Map();
    cancelControls();
    uploadFlags();
    origin = nextOrigin;
    worldMin = active.length ? sceneMin : origin;
    worldMax = active.length ? sceneMax : origin;
    if (!keepFrame && !refit) {
      const nextSpan = active.length ? Math.max(1e-6, Math.hypot(...sceneMax.map((v, k) => v-sceneMin[k]))) : 1;
      zoom = clampZoom(zoom * nextSpan / span);
      span = nextSpan;
    }
    const vertexCount = active.reduce((total, mesh) => total + mesh.vertexCount*(mesh.instances?.length ?? 1), 0);
    const triangleCount = active.reduce((total, mesh) => total + mesh.triangleCount*(mesh.instances?.length ?? 1), 0);
    canvas.dataset.vertices=vertexCount; canvas.dataset.triangles=triangleCount;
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
    setFocusBox(box) { focusBox = box; schedule(); },
    setOrbitMode(value) { orbitMode = value; cancelControls(); schedule(); },
    heightRange() { return [worldMin[2], worldMax[2]]; },
    bounds() { return [worldMin, worldMax]; },
    setHidden(next) { hidden = next; uploadFlags(); schedule(); },
    setDefaultMaterial(color, opacity) {
      defaultColor = [1,3,5].map(offset => Number.parseInt(color.slice(offset, offset + 2), 16) / 255);
      defaultOpacity = opacity;
      schedule();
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
      schedule();
    },
    setSelection(targets) {
      selection = new Map(Object.entries(targets ?? {}));
      uploadFlags();
      schedule();
    },
    setWireframe(value) { wireframe = value; schedule(); },
    dispose() {
      input.abort();
      observer.disconnect();
      cancelAnimationFrame(frame);
      releaseBodies(bodies);
      gl.deleteBuffer(tintBuffer);
      gl.deleteBuffer(selectionBuffer);
      gl.deleteProgram(program);
    }
  };
}
