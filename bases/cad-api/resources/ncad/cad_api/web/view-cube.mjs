import {t} from './i18n.mjs';
import {dot, viewAxes, views} from './viewer-camera.mjs';

const svgTag = tag => document.createElementNS('http://www.w3.org/2000/svg', tag);
const faces = [
  ['front', 'Front', 'y'], ['back', 'Back', 'y'], ['left', 'Left', 'x'],
  ['right', 'Right', 'x'], ['top', 'Top', 'z'], ['bottom', 'Bottom', 'z']
];
const facing = 1e-4;

function bindControl(node, label, activate) {
  node.setAttribute('role', 'button');
  node.setAttribute('tabindex', '0');
  node.setAttribute('aria-label', label);
  node.addEventListener('click', activate);
  node.addEventListener('keydown', event => {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    event.preventDefault();
    activate();
  });
}

export function createViewCube(svg, orient) {
  const controls = faces.map(([view, label, axis]) => {
    const [u, v, normal] = viewAxes(...views[view]);
    const face = svgTag('g'), polygon = svgTag('polygon'), text = svgTag('text');
    face.classList.add('cube-face');
    face.dataset.axis = axis;
    bindControl(face, t(label + ' view'), () => orient(views[view]));
    text.textContent = t(label);
    face.append(polygon, text);
    svg.append(face);
    const corners = [[-1,-1], [1,-1], [1,1], [-1,1]].map(([x,y]) =>
      normal.map((n,k) => n + x*u[k] + y*v[k]));
    return {face, polygon, text, u, v, normal, corners};
  });
  const signs = [-1, 1];
  const vertices = signs.flatMap(x => signs.flatMap(y => signs.map(z => {
    const node = svgTag('g'), target = svgTag('circle'), marker = svgTag('circle'), title = svgTag('title');
    const label = t(`${z > 0 ? 'Top' : 'Bottom'} ${y < 0 ? 'front' : 'back'} ${x > 0 ? 'right' : 'left'} corner`);
    const angles = [Math.atan2(x, -y), Math.atan2(z, Math.hypot(x, y))];
    node.classList.add('cube-corner');
    target.classList.add('cube-corner-hit');
    target.setAttribute('r', '8');
    marker.classList.add('cube-corner-dot');
    marker.setAttribute('r', '2');
    title.textContent = label;
    bindControl(node, label, () => orient(angles));
    node.append(title, target, marker);
    svg.append(node);
    return {node, point:[x,y,z]};
  })));
  let yaw, pitch;
  return (nextYaw, nextPitch) => {
    if (yaw === nextYaw && pitch === nextPitch) return;
    [yaw, pitch] = [nextYaw, nextPitch];
    const [right, up, eye] = viewAxes(yaw, pitch);
    const line = point => [dot(point, right), -dot(point, up)];
    const project = point => line(point).map(x => 54 + 27*x);
    for (const {face, polygon, text, u, v, normal, corners} of controls) {
      const visible = dot(normal, eye) > facing;
      face.toggleAttribute('hidden', !visible);
      if (!visible) continue;
      polygon.setAttribute('points', corners.map(point => project(point).join(',')).join(' '));
      const [a,b] = line(u), [c,d] = line(v), [x,y] = project(normal);
      text.setAttribute('transform', `matrix(${a} ${b} ${-c} ${-d} ${x} ${y})`);
    }
    for (const {node, point} of vertices) {
      const visible = point.some((sign, axis) => sign * eye[axis] > facing);
      node.toggleAttribute('hidden', !visible);
      if (visible) node.setAttribute('transform', `translate(${project(point).join(' ')})`);
    }
  };
}
