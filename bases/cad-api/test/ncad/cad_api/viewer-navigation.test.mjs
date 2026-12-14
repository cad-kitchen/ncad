import assert from 'node:assert/strict';
import test from 'node:test';
import { orbitOffset, orientationPath, panForZoom, pointAtDepth, projectPoint, projectionDepth,
  screenRay, viewAxes, viewPoint } from '../../../resources/ncad/cad_api/web/viewer-camera.mjs';
import { pickSurface } from '../../../resources/ncad/cad_api/web/viewer-picking.mjs';
import { cameraForFrame } from '../../../resources/ncad/cad_api/web/viewer-scene.mjs';
import { Vector3 } from '../../../resources/ncad/cad_api/web/vendor/three.mjs';

const close = (actual, expected) => {
  assert.equal(actual.length, expected.length);
  actual.forEach((value, axis) => assert.ok(Math.abs(value - expected[axis]) < 1e-7, `${value} ≠ ${expected[axis]}`));
};

test('cube orientation takes the short turn across ±π and eases in and out', () => {
  const start = [Math.PI - .2, .4], end = [-Math.PI + .2, -Math.PI / 2];
  const path = orientationPath(start, end);
  close(path(-1), start);
  close(path(.5), [Math.PI, (start[1] + end[1]) / 2]);
  close(path(2), [Math.PI + .2, end[1]]);
  const endAxes = viewAxes(...end);
  viewAxes(...path(1)).forEach((axis, i) => close(axis, endAxes[i]));
  assert.ok(path(.25)[0] < start[0] + .1);
  assert.ok(path(.75)[0] > start[0] + .3);
  assert.equal(orientationPath(start, [start[0] + 2 * Math.PI, start[1]]), null);
});

for (const distance of [0, 350]) {
  const lens = distance ? 'perspective' : 'orthographic';

  test(`${lens}: cube animation keeps its initial pivot at the same pixel`, () => {
    let camera = {width: 900, height: 530, pixels: 6, distance,
      axes: viewAxes(.56, .62), origin: [1200000, 4500000, 190],
      offset: [6, -4, 11], pan: [-.08, .12]};
    const pivot = pointAtDepth(camera, [450, 265], 12);
    const path = orientationPath([.56, .62], [-Math.PI / 2, 0]);
    for (let frame = 1; frame <= 20; frame++) {
      const axes = viewAxes(...path(frame / 20));
      const offset = orbitOffset(camera.axes, axes, camera.offset, camera.origin, pivot);
      camera = {...camera, axes, offset};
      close(projectPoint(camera, pivot), [450, 265]);
    }
  });

  test(`${lens}: orbit and zoom preserve the point under an off-centre cursor`, () => {
    const camera = {width: 900, height: 530, pixels: 6, distance,
      axes: viewAxes(.56, .62), origin: [1230000, 4530000, 190],
      offset: [6, -4, 11], pan: [-.08, .12]};
    const point = [1230012, 4530007, 193];
    const pixel = projectPoint(camera, point);
    const depth = viewPoint(camera, point)[2];
    const axes = viewAxes(-1.1, 1.4);
    const offset = orbitOffset(camera.axes, axes, camera.offset, camera.origin, point);
    const orbit = {...camera, axes, offset};
    close(projectPoint(orbit, point), pixel);
    close(viewPoint(orbit, point), viewPoint(camera, point));
    close(pointAtDepth(orbit, pixel, depth), point);

    const ratio = 2.6;
    const pan = panForZoom(orbit.pan, pixel, orbit.width, orbit.height, ratio);
    close(projectPoint({...orbit, pixels: orbit.pixels * ratio, pan}, point), pixel);
  });

  test(`${lens}: the picking ray covers the same clip interval as the GPU`, () => {
    const camera = {width: 800, height: 600, pixels: 12, distance,
      axes: viewAxes(.3, .8), origin: [12, 35, 7], pan: [.2, .1], offset: [5, 1, 18],
      ...projectionDepth(distance, -30, 75)};
    const pixel = [280, 175];
    const ray = screenRay(camera, pixel);
    const end = ray.origin.map((value, axis) => value + ray.direction[axis] * ray.length);
    close(projectPoint(camera, ray.origin), pixel);
    close(projectPoint(camera, end), pixel);
    const projection = cameraForFrame(camera);
    for (const [point, ndc] of [[ray.origin, -1], [end, 1]]) {
      const position = new Vector3(...point).sub(new Vector3(...camera.origin));
      close([position.project(projection).z], [ndc]);
    }
  });
}

test('surface picking uses triangle geometry and the original instance placements', () => {
  const bounds = {min: [0, 0, 0], max: [2, 2, 0]};
  const prototype = {indices: new Uint32Array([0, 1, 2]), localBounds: bounds,
    positions: new Float64Array([0, 0, 0, 2, 0, 0, 0, 2, 0])};
  const back = {...prototype, id: 'back', bounds};
  const turn = z => [0, 1, 0, -1, 0, 0, 0, 0, 1, 1, 0, z];
  const rotated = {...prototype, id: 'front', instances: [turn(4), turn(6)],
    instanceIds: ['lower', 'upper'],
    bounds: {min: [-1, 0, 4], max: [1, 2, 6]}};
  const ray = {origin: [.5, .5, 8], direction: [0, 0, -1], length: 10};
  assert.deepEqual(pickSurface([back, rotated], new Map(), ray),
    {id: 'front', instanceId: 'upper', instanceIndex: 1, point: [.5, .5, 6]});
  const hidden = new Map([['front', {instanceOpacity: new Map([['upper', 0]])}]]);
  assert.deepEqual(pickSurface([back, rotated], hidden, ray),
    {id: 'front', instanceId: 'lower', instanceIndex: 0, point: [.5, .5, 4]});
  assert.deepEqual(pickSurface([back, rotated], new Map([['front', {opacity: 0}]]), ray),
    {id: 'back', instanceId: null, instanceIndex: null, point: [.5, .5, 0]});
  assert.equal(pickSurface([back], new Map(), {...ray, origin: [1.8, 1.8, 8]}), null);
  assert.equal(pickSurface([back], new Map(), {...ray, length: 4}), null);
});

test('overlapping groups, isolated groups and ungrouped bodies keep their original picking indices', async () => {
  const {groupIndex, hiddenInstances} = await import('../../../resources/ncad/cad_api/web/groups.mjs');
  const targets = new Map([['bar 0', ['bars', 0]], ['bar 1', ['bars', 1]], ['slab', ['concrete', 0]]]);
  const index = groupIndex([{value:'A', ids:['bar 0', 'bar 1', 'no mesh']},
    {value:'B', ids:['bar 1']}, {value:'non-rendered', ids:['no mesh']}], targets);
  assert.deepEqual([...index.buckets.keys()], ['A', 'B', null]);
  const hidden = (only, ...values) => hiddenInstances(index, {only, values:new Set(values)});
  assert.deepEqual(hidden(false), new Map());
  assert.deepEqual(hidden(false, 'A'), new Map([['bars', new Set([0])]]));
  assert.deepEqual(hidden(false, 'B', 'A'), new Map([['bars', new Set([0, 1])]]));
  assert.deepEqual(hidden(true, 'B'), new Map([['bars', new Set([0])], ['concrete', new Set([0])]]));
  assert.deepEqual(hidden(true, null), new Map([['bars', new Set([0, 1])]]));
  const bounds = {min:[0,0,0], max:[1,1,1]};
  const body = {id:'bars', positions:[0,0,0,1,0,0,0,1,0], indices:[0,1,2], localBounds:bounds, bounds,
    instances:[[1,0,0,0,1,0,0,0,1,0,0,1],[1,0,0,0,1,0,0,0,1,0,0,0]], instanceIds:['bar 0','bar 1']};
  const ray = {origin:[0.2,0.2,2], direction:[0,0,-1], length:4};
  assert.equal(pickSurface([body], new Map(), ray, hidden(false,'A')).instanceIndex, 1);
  assert.equal(pickSurface([body], new Map(), ray, hidden(true,null)), null);
});

test('group colors follow visible memberships and the manifest instance order', async () => {
  const {groupIndex, groupColors} = await import('../../../resources/ncad/cad_api/web/groups.mjs');
  const groups = [{value:'plan', ids:['a','b']}, {value:'detail', ids:['a']}];
  const index = (a,b) => groupIndex(groups, new Map([['a',['bars',a]], ['b',['bars',b]], ['c',['slab',0]]]));
  const palette = new Map([['plan','#ff0000'], ['detail','#0000ff'], [null,'#000000']]);
  const all = {only:false, values:new Set()};
  const paint = (scene, prefs) => groupColors(scene, prefs, palette);
  assert.deepEqual(paint(index(0,1), all),
    new Map([['bars',new Map([[0,0x0000ff],[1,0xff0000]])], ['slab',new Map([[0,0]])]]));
  assert.deepEqual(paint(index(1,0), {only:true, values:new Set(['plan'])}),
    new Map([['bars',new Map([[1,0xff0000],[0,0xff0000]])]]));
  palette.delete('detail');
  assert.equal(paint(index(0,1),all).get('bars').get(0),0xff0000);
});

test('a saved plane uses both depth limits independently of the view method', async () => {
  const {viewFootprint} = await import('../../../resources/ncad/cad_api/web/view-region.mjs');
  const view = {
    method: 'custom',
    plane: {origin: [1, 2, 3], normal: [0, -1, 0], 'x-axis': [1, 0, 0]},
    'width-mm': 4, 'height-mm': 5, depth: {front: 2, back: 3}
  };
  assert.deepEqual(viewFootprint(view), {
    face: [[1, 0, 3], [5, 0, 3], [5, 0, 8], [1, 0, 8]],
    back: [[1, 5, 3], [5, 5, 3], [5, 5, 8], [1, 5, 8]]
  });
});

test('the section depth uses the left or right side of the drawn line, also for oblique cuts', async () => {
  const {viewFootprint} = await import('../../../resources/ncad/cad_api/web/view-region.mjs');
  const section = {mode:'section', depth:10, section:{line:[[3,5],[6,9]], bottom:-1,top:2,look:'left'}};
  const {face, back} = viewFootprint(section);
  assert.deepEqual(face, [[3,5,2],[6,9,2],[6,9,-1],[3,5,-1]]);
  assert.deepEqual(back[0], [-5,11,2]);
  assert.deepEqual(viewFootprint({...section,section:{...section.section,look:'right'}}).back[0], [11,-1,2]);
  assert.deepEqual(viewFootprint({mode:'top',window:{x:1,y:2,top:9,width:3,height:4,depth:5}}).back[2],[4,6,4]);
});

for (const distance of [0, 100]) {
  test(`picking respects a four CSS pixel aperture, clipping and visible instance IDs at distance ${distance}`, () => {
    const camera = {width:300, height:200, pixels:5, distance, pan:[0,0], axes:[[1,0,0],[0,1,0],[0,0,1]],
      origin:[0,0,0], offset:[0,0,0], ...projectionDepth(distance,-20,20)};
    const bounds = {min:[0,0,4], max:[20,1,4]}, localBounds = {min:[0,0,0],max:[20,1,0]};
    const rod = {id:'bars', positions:[0,0,0,20,0,0,0,1,0], indices:[0,1,2], bounds, localBounds,
      instances:[[1,0,0,0,1,0,0,0,1,0,0,4]],instanceIds:['bar-1']};
    const [x,y] = projectPoint(camera,[4,0,4]);
    const pick = (dy, hidden, material, bodies=[rod]) => {
      const pixel=[x,y+dy];
      return pickSurface(bodies, material ?? new Map(), screenRay(camera,pixel), hidden, {camera,pixel,radius:4});
    };
    assert.equal(pick(3.9).instanceId, 'bar-1');
    close(pick(3.9).point,[4,0,4]);
    assert.equal(pick(4.1), null);
    assert.equal(pick(3, new Map([['bars',new Set([0])]])), null);
    assert.equal(pick(3, null, new Map([['bars',{instanceOpacity:new Map([['bar-1',0]])}]])), null);
    const behind = {id:'concrete', positions:[-30,-6,0,30,-6,0,0,9,0],indices:[0,1,2],
      bounds:{min:[-30,-6,0],max:[30,9,0]},localBounds:{min:[-30,-6,0],max:[30,9,0]}};
    assert.equal(pick(3, null, null, [rod,behind]).id,'concrete');
    assert.equal(pick(3, null, null, [{...rod, instances:[[1,0,0,0,1,0,0,0,1,0,0,-28]],
      bounds:{min:[0,0,-28],max:[20,1,-28]}}]), null);
  });
}
