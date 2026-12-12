import assert from 'node:assert/strict';
import test from 'node:test';
import {axisCoordinate, clipInterval, focusFootprint, moveBoxFace, overlappingBounds} from '../../../resources/ncad/cad_api/web/viewer-clip.mjs';
import {pickSurface} from '../../../resources/ncad/cad_api/web/viewer-picking.mjs';
import {projectionDepth, projectPoint, screenRay, viewAxes} from '../../../resources/ncad/cad_api/web/viewer-camera.mjs';

const focus = {min:[10,20,0], max:[20,40,5]};

for (const distance of [0, 1000]) {
  test(`all six faces move along their world axis at projection distance ${distance}`, () => {
    const origin = [7000000,4000000,1000];
    const camera = {width:500,height:400,pixels:3,distance,origin,offset:[0,0,0],pan:[0,0],
      axes:viewAxes(.56,.62), ...projectionDepth(distance,-100,100)};
    for (const axis of [0,1,2]) for (const sign of [-1,1]) {
      const target = origin.map((v,k) => k===axis ? v+15*sign : v);
      const cursor = projectPoint(camera,target);
      assert.ok(Math.abs(axisCoordinate(screenRay(camera,cursor),origin,axis)-target[axis])<1e-6);
    }
  });
}

test('near-parallel axes use a fallback and moving one face cannot invert the box', () => {
  assert.equal(axisCoordinate({origin:[15,30,30],direction:[0,0,-1]},[15,30,5],2),null);
  assert.deepEqual(moveBoxFace(focus,'max',2,-30),{min:focus.min,max:[20,40,1]});
  assert.deepEqual(moveBoxFace(focus,'min',0,100),{min:[19,20,0],max:focus.max});
  assert.equal(moveBoxFace(focus,'min',0,NaN),focus);
});

test('focus footprint handles reverse drags and clamps to the model', () => {
  assert.deepEqual(focusFootprint([40,25],[8,60],focus),{min:[10,25],max:[20,40]});
  assert.equal(focusFootprint([5,12],[2,50],focus),null);
  assert.equal(focusFootprint([12,25],[12,30],focus),null);
  assert.equal(overlappingBounds(focus,{min:[20,25,5],max:[21,30,6]}),true);
  assert.equal(overlappingBounds(focus,{min:[20,25,6],max:[21,30,7]}),false);
  assert.deepEqual(clipInterval([15,23,-4],[0,0,1],focus,12),[4,9]);
  assert.deepEqual(clipInterval([15,23,-4],[0,0,1],focus,7),[4,7]);
  assert.equal(clipInterval([8,23,-4],[0,0,1],focus,12),null);
});

const triangle = {id:'bars', positions:[0,0,0,8,0,0,0,8,0], indices:[0,1,2], localBounds:{min:[0,0,0],max:[8,8,0]},
  bounds:{min:[12,23,2],max:[20,31,8]}, instanceIds:['upper','lower'],
  instances:[8,2].map(z => [1,0,0,0,1,0,0,0,1,12,23,z])};

test('the front clipped body does not intercept selection of a lower instance', () => {
  const ray = {origin:[14,25,16], direction:[0,0,-1], length:20};
  assert.equal(pickSurface([triangle],new Map(),ray)?.instanceId,'upper');
  assert.equal(pickSurface([triangle],new Map(),ray,null,null,1,focus)?.instanceId,'lower');
  assert.equal(pickSurface([triangle],new Map(),ray,new Map([['bars',new Set([1])]]),null,1,focus),null);
  assert.equal(pickSurface([triangle],new Map(),ray,null,null,1,{min:[10,20,3],max:[20,40,5]}),null);
});

test('picking near a cut line cannot select an edge outside the focus box', () => {
  const camera = {width:300, height:200, pixels:10, distance:0, pan:[0,0], axes:[[1,0,0],[0,1,0],[0,0,1]],
    origin:[15,25,0], offset:[0,0,0], ...projectionDepth(0,-20,20)};
  const clip = {min:[14,20,0],max:[20,40,5]};
  const pick = point => {
    const pixel = projectPoint(camera,point);
    return pickSurface([triangle],new Map(),screenRay(camera,pixel),null,{camera,pixel,radius:4},1,clip);
  };
  assert.equal(pick([13.5,23,2]),null);
  assert.equal(pick([14.5,22.75,2])?.instanceId,'lower');
});
