import assert from 'node:assert/strict';
import test from 'node:test';
import {Vector3} from '../../../resources/ncad/cad_api/web/vendor/three.mjs';
import {projectPoint, projectionDepth, viewAxes} from '../../../resources/ncad/cad_api/web/viewer-camera.mjs';
import {cameraForFrame, clippingPlanes, createScene, setSceneMeshes, styleScene} from '../../../resources/ncad/cad_api/web/viewer-scene.mjs';

const origin = [450000000, 120000000, 200];
for (const distance of [0, 350]) {
  test(`Three.js projects the same pixels as CAD tools at distance ${distance}`, () => {
    const frame = {
      width: 900, height: 530, pixels: 6, distance, origin,
      axes: viewAxes(.56, .62), offset: [6, -4, 11], pan: [-.08, .12],
      ...projectionDepth(distance, -30, 75)
    };
    const camera = cameraForFrame(frame);
    const project = point => new Vector3().fromArray(point).sub(new Vector3(...origin)).project(camera);
    const point = [450000012, 120000007, 193];
    const [x, y] = projectPoint(frame, point);
    const projected = project(point);
    assert.ok(Math.abs((1 + projected.x) * frame.width / 2 - x) < 1e-6);
    assert.ok(Math.abs((1 - projected.y) * frame.height / 2 - y) < 1e-6);
  });
}

test('a standalone mesh retains sub-unit detail at large survey coordinates', () => {
  const scene = createScene();
  const [x, y, z] = origin;
  const mesh = {
    id: 'plate', triangleCount: 1, vertexCount: 3, indices: new Int32Array([0,1,2]),
    positions: new Float64Array([x,y,z, x+.25,y,z, x,y+.25,z])
  };
  const {bodies, origin: center} = setSceneMeshes(scene, [], [mesh]);
  assert.deepEqual(center, [x+.125, y+.125, z]);
  const points = bodies[0].model.geometry.attributes.position;
  assert.equal(points.getX(1) - points.getX(0), .25);
  assert.equal(points.getY(2) - points.getY(0), .25);
  setSceneMeshes(scene, bodies, []);
});

test('focus planes clip the same rebased coordinates as the model', () => {
  const planes = clippingPlanes({min: origin, max: origin.map(v => v + 3)}, origin);
  const inside = point => planes.every(plane => plane.distanceToPoint(point) >= 0);
  assert.ok(inside(new Vector3(1, 2, 3)));
  assert.ok(!inside(new Vector3(1, 2, 4)));
  assert.ok(!inside(new Vector3(-1, 2, 3)));
  assert.deepEqual(clippingPlanes(null, origin), []);
});

test('shared geometry survives placement changes, hidden instances and changes in opacity', () => {
  const scene = createScene();
  const place = x => [0, 1, 0, -1, 0, 0, 0, 0, 1, origin[0] + x, origin[1], origin[2]];
  const mesh = {
    id: 'bars', instanceIds: ['left', 'middle', 'right'], instances: [place(0), place(4), place(8)],
    positions: new Float64Array([0,0,0, 2,0,0, 2,2,0, 0,2,0]),
    indices: new Int32Array([0,1,2, 0,2,3]), vertexCount: 4, triangleCount: 2
  };
  const {bodies, origin: center, min, max} = setSceneMeshes(scene, [], [mesh]);
  assert.deepEqual(min, [origin[0] - 2, origin[1], origin[2]]);
  assert.deepEqual(max, [origin[0] + 8, origin[1] + 2, origin[2]]);
  const style = {
    defaultColor: [1,1,1], defaultOpacity: 1, selection: new Map([['bars', [2]]]),
    hidden: new Map([['bars', new Set([0])]]), colors: new Map([['bars', new Map([[1, 0xff0000]])]]),
    materials: new Map([['bars', {instanceOpacity: new Map([['middle', .5]])}]])
  };
  styleScene(scene, bodies, center, style);
  const surfaces = () => scene.children.filter(child => child.isMesh);
  const lines = () => surfaces().map(mesh => mesh.children[0]);
  const opaque = surfaces().find(mesh => !mesh.material.transparent);
  const translucent = surfaces().find(mesh => mesh.material.transparent);
  assert.equal(opaque.geometry, translucent.geometry);
  assert.equal(translucent.material.opacity, .5);
  assert.equal(surfaces().length, 2);
  assert.equal(translucent.material.color.getHex(), 0xff0000);
  assert.deepEqual(new Vector3(2, 0, 0).applyMatrix4(opaque.matrix).toArray(), [5, 1, 0]);
  assert.ok(opaque.material.color.b > opaque.material.color.r);
  assert.equal(lines()[0].geometry.attributes.position.count, 8);
  const moved = {...mesh, instances: [place(5)]};
  const next = setSceneMeshes(scene, bodies, [moved], center);
  styleScene(scene, next.bodies, center, {...style, hidden: new Map(), wireframe: true});
  assert.equal(surfaces().length, 1);
  assert.equal(surfaces()[0].geometry, opaque.geometry);
  assert.equal(lines()[0].geometry.attributes.position.count, 10);
  let disposed = false;
  opaque.geometry.addEventListener('dispose', () => { disposed = true; });
  setSceneMeshes(scene, next.bodies, []);
  assert.ok(disposed);
  assert.equal(surfaces().length + lines().length, 0);
});

test('overlapping tinted instances can be depth-sorted independently while sharing geometry', () => {
  const scene = createScene();
  const place = z => [1,0,0, 0,1,0, 0,0,1, 0,0,z];
  const mesh = {
    id: 'pair', instances: [place(1), place(0)], vertexCount: 3, triangleCount: 1,
    positions: new Float64Array([0,0,0, 1,0,0, 0,1,0]), indices: new Int32Array([0,1,2])
  };
  const {bodies, origin} = setSceneMeshes(scene, [], [mesh]);
  const style = {
    defaultColor: [1,1,1], defaultOpacity: .5, selection: new Map(), hidden: new Map(),
    colors: new Map([['pair', new Map([[0, 0xff0000], [1, 0x0000ff]])]]), materials: new Map()
  };
  styleScene(scene, bodies, origin, style);
  const surfaces = () => scene.children.filter(child => child.isMesh);
  assert.equal(surfaces().length, 2);
  const [red, blue] = surfaces();
  assert.equal(red.geometry, blue.geometry);
  scene.updateMatrixWorld();
  assert.equal(red.matrixWorld.elements[14], .5);
  assert.equal(blue.matrixWorld.elements[14], -.5);
  assert.equal(red.material.color.getHex(), 0xff0000);
  assert.equal(blue.material.color.getHex(), 0x0000ff);
  styleScene(scene, bodies, origin, {...style, defaultOpacity: 1});
  assert.equal(surfaces().length, 1);
  assert.equal(surfaces()[0].count, 2);
  setSceneMeshes(scene, bodies, []);
});
