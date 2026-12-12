export const views = {
  iso: [.56, .62], top: [0, Math.PI / 2], bottom: [0, -Math.PI / 2],
  front: [0, 0], right: [Math.PI / 2, 0], back: [Math.PI, 0], left: [-Math.PI / 2, 0]
};
export const dot = (a, b) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];

export function orientationPath([yaw, pitch], [targetYaw, targetPitch]) {
  const delta = targetYaw - yaw;
  const dyaw = Math.atan2(Math.sin(delta), Math.cos(delta));
  const dpitch = targetPitch - pitch;
  if (Math.abs(dyaw) < 1e-8 && Math.abs(dpitch) < 1e-8) return null;
  return progress => {
    const t = Math.max(0, Math.min(1, progress));
    const eased = t * t * (3 - 2 * t);
    return [yaw + dyaw * eased, pitch + dpitch * eased];
  };
}

export function viewAxes(yaw, pitch) {
  const c = Math.cos(yaw), s = Math.sin(yaw);
  const cp = Math.cos(pitch), sp = Math.sin(pitch);
  return [[c, s, 0], [-sp * s, sp * c, cp], [cp * s, -cp * c, sp]];
}

export function viewPoint({axes, origin, offset}, point) {
  const local = point.map((value, axis) => value - origin[axis]);
  return axes.map((basis, axis) => dot(local, basis) + offset[axis]);
}

export function orbitOffset(previous, next, offset, worldOrigin, pivot) {
  const local = pivot.map((value, axis) => value - worldOrigin[axis]);
  return offset.map((value, axis) => value + dot(local, previous[axis]) - dot(local, next[axis]));
}

export function projectionDepth(distance, minimum, maximum) {
  if (!distance) {
    const range = maximum - minimum;
    return {front: maximum, back: minimum, clip: [-2 / range, (maximum + minimum) / range]};
  }
  const margin = distance * .0005;
  const near = Math.max(margin, distance - maximum);
  const far = Math.max(near + margin, distance - minimum);
  const a = (far + near) / (far - near);
  const b = 2 * far * near / ((far - near) * distance);
  return {front: distance - near, back: distance - far, clip: [-a / distance, a - b]};
}

export const perspectiveWeight = (distance, depth) => distance ? 1 - depth / distance : 1;

export function projectPoint(camera, point) {
  const [x, y, z] = viewPoint(camera, point);
  const {width, height, pan, pixels, distance} = camera;
  const scale = pixels / Math.max(.0005, perspectiveWeight(distance, z));
  return [(1 + pan[0]) * width / 2 + x * scale, (1 - pan[1]) * height / 2 - y * scale];
}

export function pointAtDepth(camera, [x, y], depth) {
  const {axes: [right, up, eye], origin, offset, width, height, pan, pixels, distance} = camera;
  const weight = perspectiveWeight(distance, depth);
  const u = (x - (1 + pan[0]) * width / 2) / pixels * weight - offset[0];
  const v = ((1 - pan[1]) * height / 2 - y) / pixels * weight - offset[1];
  const z = depth - offset[2];
  return origin.map((value, axis) => value + right[axis] * u + up[axis] * v + eye[axis] * z);
}

export function screenRay(camera, pixel) {
  const origin = pointAtDepth(camera, pixel, camera.front);
  const end = pointAtDepth(camera, pixel, camera.back);
  const delta = end.map((value, axis) => value - origin[axis]);
  const length = Math.hypot(...delta);
  return {origin, length, direction: delta.map(value => value / length)};
}

export function panForZoom(pan, [x, y], width, height, ratio) {
  const anchor = [2 * x / width - 1, 1 - 2 * y / height];
  return anchor.map((value, axis) => value - (value - pan[axis]) * ratio);
}
