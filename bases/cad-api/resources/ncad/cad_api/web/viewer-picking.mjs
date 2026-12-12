import { dot, perspectiveWeight, projectPoint, viewPoint } from './viewer-camera.mjs';
import { clipInterval, overlappingBounds } from './viewer-clip.mjs';

function triangleDepth(points, a, b, c, origin, direction, limit, near, far) {
  const ax = points[a], ay = points[a + 1], az = points[a + 2];
  const ux = points[b] - ax, uy = points[b + 1] - ay, uz = points[b + 2] - az;
  const vx = points[c] - ax, vy = points[c + 1] - ay, vz = points[c + 2] - az;
  const [dx, dy, dz] = direction;
  const px = dy * vz - dz * vy, py = dz * vx - dx * vz, pz = dx * vy - dy * vx;
  const det = ux * px + uy * py + uz * pz;
  if (Math.abs(det) < 1e-14) return limit;
  const ox = origin[0] - ax, oy = origin[1] - ay, oz = origin[2] - az;
  const u = (ox * px + oy * py + oz * pz) / det;
  if (u < -1e-10 || u > 1 + 1e-10) return limit;
  const qx = oy * uz - oz * uy, qy = oz * ux - ox * uz, qz = ox * uy - oy * ux;
  const v = (dx * qx + dy * qy + dz * qz) / det;
  if (v < -1e-10 || u + v > 1 + 1e-10) return limit;
  const distance = (vx * qx + vy * qy + vz * qz) / det;
  return distance >= near && distance <= far && distance < limit ? distance : limit;
}

function hitDepth({positions, indices}, origin, direction, limit, near, far) {
  for (let i = 0; i < indices.length; i += 3) {
    limit = triangleDepth(positions, indices[i] * 3, indices[i + 1] * 3, indices[i + 2] * 3,
      origin, direction, limit, near, far);
  }
  return limit;
}

// Clip before projecting so a segment crossing a clipping plane can still be selected.
function nearEdge(camera, pixel, a, b, za, zb, best, focus) {
  const segment = b.map((v, k) => v - a[k]);
  const visible = focus ? clipInterval(a, segment, focus, 1) : [0, 1];
  if (!visible) return best;
  let [lo, hi] = visible;
  if (za !== zb) {
    const near = (camera.front - za) / (zb - za), far = (camera.back - za) / (zb - za);
    lo = Math.max(lo, Math.min(near, far));
    hi = Math.min(hi, Math.max(near, far));
    if (lo > hi) return best;
  } else if (za < camera.back || za > camera.front) return best;
  const at = t => a.map((v, k) => v + t * segment[k]);
  const p = projectPoint(camera, lo ? at(lo) : a), q = projectPoint(camera, hi < 1 ? at(hi) : b);
  const dx = q[0] - p[0], dy = q[1] - p[1], length2 = dx*dx + dy*dy;
  const u = length2 ? Math.min(1, Math.max(0, ((pixel[0]-p[0])*dx + (pixel[1]-p[1])*dy) / length2)) : (za >= zb ? 0 : 1);
  const miss = Math.hypot(p[0] + u*dx - pixel[0], p[1] + u*dy - pixel[1]);
  if (miss > best.miss) return best;
  const w0 = perspectiveWeight(camera.distance, za + lo*(zb-za));
  const w1 = perspectiveWeight(camera.distance, za + hi*(zb-za));
  const t = lo + (hi-lo) * (u*w0) / ((1-u)*w1 + u*w0);
  const depth = za + t*(zb-za);
  return miss < best.miss || depth > best.depth ? {miss, depth, point:at(t)} : best;
}

function pickEdges(body, matrix, camera, pixel, best, focus) {
  // After an exact miss the closest projected triangle edge also covers smooth silhouettes.
  const projected = new Map(), {positions, indices} = body;
  function vertex(i) {
    if (!projected.has(i)) {
      const x = positions[3*i], y = positions[3*i+1], z = positions[3*i+2];
      const point = matrix ? [0,1,2].map(k => x*matrix[k] + y*matrix[k+3] + z*matrix[k+6] + matrix[k+9]) : [x,y,z];
      projected.set(i, {point, depth:viewPoint(camera, point)[2]});
    }
    return projected.get(i);
  }
  for (let i=0; i<indices.length; i+=3) {
    for (let k=0; k<3; k++) {
      const a = vertex(indices[i+k]), b = vertex(indices[i+(k+1)%3]);
      best = nearEdge(camera, pixel, a.point, b.point, a.depth, b.depth, best, focus);
    }
  }
  return best;
}

export function pickSurface(bodies, materials, {origin, direction, length}, hidden, aperture, defaultOpacity = 1, focus) {
  const margin = aperture ? aperture.radius * perspectiveWeight(aperture.camera.distance, aperture.camera.back) / aperture.camera.pixels : 0;
  const exact = focus ? clipInterval(origin, direction, focus, length) : [0, length];
  if (!exact && (!aperture || !clipInterval(origin, direction, focus, length, margin))) return null;
  let closest = length, hit = null;
  const candidates = [];
  for (const body of bodies) {
    const excluded = hidden?.get(body.id);
    if (excluded?.size === (body.instances?.length ?? 1)) continue;
    const material = materials.get(body.id);
    if (focus && !overlappingBounds(body.bounds, focus)) continue;
    if (!clipInterval(origin, direction, body.bounds, closest, margin)) continue;
    const count = body.instances?.length ?? 1;
    for (let index=0; index<count; index++) {
      if (excluded?.has(index)) continue;
      const matrix = body.instances?.[index];
      const instanceId = matrix ? body.instanceIds?.[index] ?? index : null;
      if ((material?.instanceOpacity?.get(instanceId) ?? material?.opacity ?? defaultOpacity) === 0) continue;
      let localOrigin = origin, localDirection = direction;
      if (matrix) {
        const d = origin.map((v,k) => v - matrix[9+k]);
        localOrigin = [0,3,6].map(k => dot(d, [matrix[k],matrix[k+1],matrix[k+2]]));
        localDirection = [0,3,6].map(k => dot(direction, [matrix[k],matrix[k+1],matrix[k+2]]));
      }
      const span = exact && clipInterval(localOrigin, localDirection, body.localBounds, closest);
      const canHit = span && span[0] <= exact[1] && span[1] >= exact[0];
      const depth = canHit ? hitDepth(body, localOrigin, localDirection, closest, exact[0], exact[1]) : closest;
      if (depth < closest) {
        closest = depth;
        hit = {id:body.id, instanceIndex:matrix ? index : null, instanceId};
      } else if (aperture && !hit && (span || clipInterval(localOrigin, localDirection, body.localBounds, closest, margin))) {
        candidates.push({body, matrix, index, instanceId});
      }
    }
  }
  if (hit) return {...hit, point:origin.map((v,k) => v + direction[k]*closest)};
  let best = {miss:aperture?.radius, depth:-Infinity};
  for (const {body, matrix, index, instanceId} of candidates) {
    const next = pickEdges(body, matrix, aperture.camera, aperture.pixel, best, focus);
    if (next !== best) {
      best = next;
      hit = {id:body.id, instanceIndex:matrix ? index : null, instanceId, point:best.point};
    }
  }
  return hit;
}
