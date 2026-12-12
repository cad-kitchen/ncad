export function overlappingBounds(a, b) {
  return a.min.every((value, axis) => value <= b.max[axis] && a.max[axis] >= b.min[axis]);
}

// Intersect a parametric line with an axis-aligned volume. A direction from a
// segment's first endpoint to its second uses the same calculation with limit 1.
export function clipInterval(origin, direction, {min, max}, limit, margin = 0) {
  let near = 0, far = limit;
  for (let axis = 0; axis < 3; axis++) {
    const from = origin[axis], along = direction[axis];
    if (Math.abs(along) < 1e-12) {
      if (from < min[axis] - margin || from > max[axis] + margin) return null;
    } else {
      const a = (min[axis] - margin - from) / along, b = (max[axis] + margin - from) / along;
      near = Math.max(near, Math.min(a, b));
      far = Math.min(far, Math.max(a, b));
      if (near > far) return null;
    }
  }
  return [near, far];
}

export function focusFootprint([x0, y0], [x1, y1], {min, max}) {
  const low = [Math.max(min[0], Math.min(x0, x1)), Math.max(min[1], Math.min(y0, y1))];
  const high = [Math.min(max[0], Math.max(x0, x1)), Math.min(max[1], Math.max(y0, y1))];
  return low.every((value, axis) => value < high[axis]) ? {min: low, max: high} : null;
}

// Closest point on the world axis through the handle to the cursor ray.
export function axisCoordinate({origin, direction}, point, axis) {
  const along = direction[axis], denominator = 1 - along * along;
  if (denominator < .025) return null;
  const delta = origin.map((value, k) => value - point[k]);
  const projected = direction.reduce((sum, value, k) => sum + value * delta[k], 0);
  return point[axis] + (delta[axis] - along * projected) / denominator;
}

export function moveBoxFace(box, side, axis, coordinate) {
  if (!Number.isFinite(coordinate)) return box;
  const gap = Math.min(1, box.max[axis] - box.min[axis]);
  const value = side === 'min'
    ? Math.min(coordinate, box.max[axis] - gap)
    : Math.max(coordinate, box.min[axis] + gap);
  if (value === box[side][axis]) return box;
  const edge = [...box[side]];
  edge[axis] = value;
  return {...box, [side]:edge};
}
