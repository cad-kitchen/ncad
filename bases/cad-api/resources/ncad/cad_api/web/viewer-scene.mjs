import {
  AmbientLight, Box3, BufferAttribute, BufferGeometry, Color, DirectionalLight, DoubleSide,
  EdgesGeometry, InstancedBufferAttribute, InstancedBufferGeometry, InstancedMesh,
  LineBasicMaterial, LineSegments, Matrix4, Mesh, MeshLambertMaterial, OrthographicCamera,
  PerspectiveCamera, Plane, Scene, SRGBColorSpace, Vector3, WireframeGeometry
} from './vendor/three.mjs';

export function createScene() {
  const scene = new Scene();
  const light = new DirectionalLight(0xffffff, Math.PI * .34);
  light.position.set(-.5, .75, .42);
  scene.add(new AmbientLight(0xffffff, Math.PI * .66), light);
  return scene;
}

// Keep saved views, screen-space handles and the picking ray in the same frame.
export function cameraForFrame(frame, camera) {
  const {width, height, axes: [right, up, eye], offset, pan, pixels, distance, front, back} = frame;
  if (distance) {
    if (!camera?.isPerspectiveCamera) camera = new PerspectiveCamera();
    camera.fov = 2 * Math.atan(height / (2 * pixels * distance)) * 180 / Math.PI;
  } else {
    if (!camera?.isOrthographicCamera) camera = new OrthographicCamera();
    camera.right = width / (2 * pixels);
    camera.left = -camera.right;
    camera.top = height / (2 * pixels);
    camera.bottom = -camera.top;
  }
  const depth = distance || front;
  camera.near = depth - front;
  camera.far = depth - back;
  camera.setViewOffset(width, height, -pan[0] * width / 2, pan[1] * height / 2, width, height);
  camera.matrixAutoUpdate = false;
  camera.matrix.set(
    ...right, offset[0],
    ...up, offset[1],
    ...eye, offset[2] - depth,
    0, 0, 0, 1
  ).invert();
  camera.updateMatrixWorld(true);
  return camera;
}

export function clippingPlanes(box, origin) {
  if (!box) return [];
  return origin.flatMap((center, axis) => [
    new Plane(new Vector3().setComponent(axis, 1), center - box.min[axis]),
    new Plane(new Vector3().setComponent(axis, -1), box.max[axis] - center)
  ]);
}

function placement(matrix, values, origin) {
  if (!values) return matrix.identity();
  return matrix.set(
    values[0], values[3], values[6], values[9] - origin[0],
    values[1], values[4], values[7], values[10] - origin[1],
    values[2], values[5], values[8], values[11] - origin[2],
    0, 0, 0, 1
  );
}

const limits = box => ({min: box.min.toArray(), max: box.max.toArray()});

function measure(mesh, bounds) {
  const local = new Box3().setFromArray(mesh.positions);
  const world = new Box3();
  if (mesh.instances) {
    const matrix = new Matrix4(), placed = new Box3(), zero = [0, 0, 0];
    for (const values of mesh.instances) {
      placement(matrix, values, zero);
      world.union(placed.copy(local).applyMatrix4(matrix));
    }
  } else world.copy(local);
  bounds.union(world);
  return {...mesh, bounds: limits(world), localBounds: limits(local), instanceCount: mesh.instances?.length ?? 1};
}

function geometryFor(body, origin) {
  // Subtract in Float64 before quantizing survey coordinates for the GPU.
  const points = new Float32Array(body.positions.length);
  if (body.instances) points.set(body.positions);
  else for (let i = 0; i < points.length; i++) points[i] = body.positions[i] - origin[i % 3];
  const indices = new Uint32Array(body.indices.buffer, body.indices.byteOffset, body.indices.length);
  const geometry = new BufferGeometry();
  geometry.setAttribute('position', new BufferAttribute(points, 3));
  geometry.setIndex(new BufferAttribute(indices, 1));
  geometry.computeVertexNormals();
  return geometry;
}

function disposeBatch(scene, {surface, lines}) {
  scene.remove(surface);
  if (surface.isInstancedMesh) {
    surface.dispose();
    lines.geometry.dispose();
  }
  surface.material.dispose();
  lines.material.dispose();
}

export function setSceneMeshes(scene, previous, meshes, fixedOrigin) {
  const bounds = new Box3();
  const bodies = meshes.filter(mesh => mesh.triangleCount && mesh.instances?.length !== 0)
    .map(mesh => measure(mesh, bounds));
  const origin = fixedOrigin ?? bounds.getCenter(new Vector3()).toArray();
  const remaining = new Map(previous.map(body => [body.id, body]));
  for (const body of bodies) {
    const old = remaining.get(body.id);
    if (old?.positions === body.positions && old.indices === body.indices &&
        Boolean(old.instances) === Boolean(body.instances) &&
        (body.instances || old.origin.every((v, axis) => v === origin[axis]))) {
      body.model = old.model;
      remaining.delete(body.id);
    } else {
      body.model = {geometry: geometryFor(body, origin), batches: new Map()};
    }
    body.origin = origin;
  }
  for (const {model} of remaining.values()) {
    for (const batch of model.batches.values()) disposeBatch(scene, batch);
    model.geometry.dispose();
    model.edges?.dispose();
    model.wire?.dispose();
  }
  return {bodies, origin, ...(bounds.isEmpty() ? {min: origin, max: origin} : limits(bounds))};
}

function createBatch(scene, model, opacity, count, wireframe) {
  const blending = {opacity, transparent: opacity < 1, depthWrite: opacity === 1};
  const material = new MeshLambertMaterial({
    ...blending, side: DoubleSide, polygonOffset: true, polygonOffsetFactor: 1, polygonOffsetUnits: 1
  });
  const source = wireframe
    ? (model.wire ??= new WireframeGeometry(model.geometry))
    : (model.edges ??= new EdgesGeometry(model.geometry, 15));
  if (count === 1) {
    const surface = new Mesh(model.geometry, material);
    surface.matrixAutoUpdate = false;
    const lines = new LineSegments(source, new LineBasicMaterial(blending));
    surface.add(lines);
    scene.add(surface);
    return {surface, lines, wireframe, capacity: count};
  }
  // Render the edges with the same instance transforms as the solid, in one draw.
  const surface = new InstancedMesh(model.geometry, material, count);
  const edges = new InstancedBufferGeometry();
  // Each batch owns its GPU attributes. The CPU edge data is shared.
  edges.setAttribute('position', new BufferAttribute(source.attributes.position.array, 3));
  edges.setAttribute('instanceMatrix', surface.instanceMatrix);
  edges.setAttribute('color', new InstancedBufferAttribute(new Float32Array(3 * count), 3));
  const outline = new LineBasicMaterial({...blending, vertexColors: true});
  outline.defines = {USE_INSTANCING: 1};
  const lines = new LineSegments(edges, outline);
  surface.add(lines);
  scene.add(surface);
  return {surface, lines, wireframe, capacity: count};
}

function visibleInstances(body, material, hidden, defaultOpacity, separate) {
  const batches = new Map();
  for (let index = 0; index < body.instanceCount; index++) {
    if (hidden?.has(index)) continue;
    const id = body.instanceIds?.[index] ?? index;
    const opacity = material?.instanceOpacity?.get(id) ?? material?.opacity ?? defaultOpacity;
    if (opacity <= 0) continue;
    // Three.js sorts transparent objects, but cannot reorder instances within one draw.
    const key = opacity < 1 && separate ? index : 'shared';
    if (!batches.has(key)) batches.set(key, {opacity, indices: []});
    batches.get(key).indices.push(index);
  }
  return batches;
}

export function styleScene(scene, bodies, origin, style) {
  const matrix = new Matrix4(), fill = new Color(), stroke = new Color();
  for (const body of bodies) {
    const {id, model} = body;
    const material = style.materials.get(id);
    const color = material?.color ?? style.defaultColor;
    const tints = style.colors.get(id);
    const selected = style.selection.get(id) === null ? null : new Set(style.selection.get(id));
    const separate = material?.instanceOpacity?.size || tints?.size || selected?.size;
    const visible = visibleInstances(body, material, style.hidden.get(id), style.defaultOpacity, separate);
    for (const [key, batch] of model.batches) {
      const next = visible.get(key);
      if (!next || next.indices.length > batch.capacity || batch.wireframe !== style.wireframe ||
          batch.surface.material.opacity !== next.opacity) {
        disposeBatch(scene, batch);
        model.batches.delete(key);
      }
    }
    for (const [key, {opacity, indices}] of visible) {
      if (!model.batches.has(key)) {
        model.batches.set(key, createBatch(scene, model, opacity, indices.length, style.wireframe));
      }
      const {surface, lines} = model.batches.get(key);
      indices.forEach((index, slot) => {
        placement(matrix, body.instances?.[index], origin);
        if (selected === null || selected.has(index)) {
          fill.setHex(0x1f6bd6);
          stroke.setHex(0x0a409c);
        } else if (tints?.has(index)) {
          fill.setHex(tints.get(index));
          stroke.copy(fill).multiplyScalar(.38);
        } else {
          fill.setRGB(...color, SRGBColorSpace);
          stroke.setRGB(...color.map(v => .0765 + v * .15), SRGBColorSpace);
        }
        if (surface.isInstancedMesh) {
          surface.setMatrixAt(slot, matrix);
          surface.setColorAt(slot, fill);
          lines.geometry.attributes.color.setXYZ(slot, stroke.r, stroke.g, stroke.b);
        } else {
          surface.matrix.copy(matrix);
          surface.matrixWorldNeedsUpdate = true;
          surface.material.color.copy(fill);
          lines.material.color.copy(stroke);
        }
      });
      if (!surface.isInstancedMesh) continue;
      surface.count = lines.geometry.instanceCount = indices.length;
      surface.instanceMatrix.needsUpdate = true;
      surface.instanceColor.needsUpdate = true;
      lines.geometry.attributes.color.needsUpdate = true;
      surface.computeBoundingSphere();
      lines.boundingSphere = surface.boundingSphere;
    }
  }
}
