const svgNS = 'http://www.w3.org/2000/svg';

export function viewFootprint(view) {
  if (view.plane) {
    const {origin, normal, 'x-axis': x} = view.plane;
    const [a, b, c] = normal, [u, v, w] = x;
    const y = [b*w-c*v, c*u-a*w, a*v-b*u];
    const width = view['width-mm'], height = view['height-mm'];
    const corners = z => [[0, 0], [width, 0], [width, height], [0, height]].map(([i, j]) =>
      origin.map((n, k) => n + i*x[k] + j*y[k] + z*normal[k]));
    return {face: corners(view.depth.front), back: corners(-view.depth.back)};
  }
  if (view.mode === 'top') {
    const {x, y, width, height, top, depth} = view.window;
    const face = [
      [x, y, top],
      [x + width, y, top],
      [x + width, y + height, top],
      [x, y + height, top]
    ];
    return {face, back: face.map(([x, y, z]) => [x, y, z - depth])};
  }
  const {
    line: [a, b],
    bottom,
    top,
    look
  } = view.section;
  const length = Math.hypot(b[0] - a[0], b[1] - a[1]) || 1;
  const sign = look === 'left' ? 1 : -1;
  const normal = [(sign * (a[1] - b[1])) / length, (sign * (b[0] - a[0])) / length];
  const face = [
    [...a, top],
    [...b, top],
    [...b, bottom],
    [...a, bottom]
  ];
  return {face, back: face.map(([x, y, z]) => [x + view.depth * normal[0], y + view.depth * normal[1], z])};
}

export function createRegionEditor(svg, viewer, {getView, preview, commit, cancel}) {
  let creating, drag, first, cursor;
  const z = (view) => (view.mode === 'top' ? view.window.top : view.section.top);
  const point = (e, v) => viewer.planePoint(e.clientX, e.clientY, z(v));
  function fromPoints(view, a, b) {
    if (view.mode === 'section') return {...view, section: {...view.section, line: [a, b]}};
    return {
      ...view,
      window: {
        ...view.window,
        x: Math.min(a[0], b[0]),
        y: Math.min(a[1], b[1]),
        width: Math.abs(b[0] - a[0]),
        height: Math.abs(b[1] - a[1])
      }
    };
  }
  function valid(v) {
    if (v.mode === 'top') return v.window.width >= 0.1 && v.window.height >= 0.1;
    const [a, b] = v.section.line;
    return Math.hypot(a[0] - b[0], a[1] - b[1]) >= 0.1;
  }
  function moved(d, p) {
    const v = d.start,
      shape = viewFootprint(v).face,
      delta = p.map((n, i) => n - d.p[i]);
    if (d.handle === 'move') {
      if (v.mode === 'top')
        return {...v, window: {...v.window, x: v.window.x + delta[0], y: v.window.y + delta[1]}};
      return {...v, section: {...v.section, line: v.section.line.map((pt) => pt.map((n, i) => n + delta[i]))}};
    }
    const i = Number(d.handle);
    if (v.mode === 'section') {
      const line = v.section.line.slice();
      line[i] = p;
      return {...v, section: {...v.section, line}};
    }
    return fromPoints(v, shape[(i + 2) % 4], p);
  }
  function redraw() {
    svg.replaceChildren();
    const view = creating ? first && cursor && fromPoints(creating, first, cursor) : getView();
    if (!view || !svg.clientWidth) return;
    const {face, back} = viewFootprint(view);
    const project = (points) => points.map((p) => viewer.projectPoint(p));
    const front = project(face),
      far = project(back);
    function element(tag, attrs) {
      const e = document.createElementNS(svgNS, tag);
      for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
      svg.append(e);
      return e;
    }
    const poly = (pts, css, handle) =>
      element('polygon', {
        points: pts.map((p) => p.join(',')).join(' '),
        class: css,
        ...(handle ? {'data-handle': handle} : {})
      });
    const line = (a, b, css) => element('line', {x1: a[0], y1: a[1], x2: b[0], y2: b[1], class: css});
    poly(far, 'region-depth');
    for (let i = 0; i < 4; i++) line(front[i], far[i], 'region-depth');
    poly(front, 'region-face');
    if (view.plane) return;
    poly(front, 'region-hit', 'move');
    if (view.mode === 'section') {
      const mid = (a, b) => a.map((v, i) => (v + b[i]) / 2);
      const a = mid(front[0], front[1]),
        b = mid(far[0], far[1]);
      const len = Math.hypot(b[0] - a[0], b[1] - a[1]);
      if (len > 0.1) {
        const unit = b.map((v, i) => (v - a[i]) / len),
          tip = a.map((v, i) => v + 30 * unit[i]);
        line(a, tip, 'region-arrow');
        poly(
          [
            tip,
            [tip[0] - 8 * unit[0] - 4 * unit[1], tip[1] - 8 * unit[1] + 4 * unit[0]],
            [tip[0] - 8 * unit[0] + 4 * unit[1], tip[1] - 8 * unit[1] - 4 * unit[0]]
          ],
          'region-arrowhead'
        );
      }
    }
    for (const [i, [x, y]] of front.slice(0, view.mode === 'top' ? 4 : 2).entries())
      element('rect', {x: x - 4, y: y - 4, width: 8, height: 8, class: 'region-handle', 'data-handle': i});
  }
  function stop() {
    creating = null;
    drag = null;
    first = null;
    cursor = null;
    svg.classList.remove('region-creating');
    redraw();
  }
  function finishCreation(view) {
    stop();
    commit(view, true);
  }
  svg.onpointerdown = (e) => {
    if (e.button !== 0) return;
    const view = creating || getView(),
      handle = e.target.dataset.handle;
    if (!view || (!creating && !handle)) return;
    const p = point(e, view);
    if (!p) return;
    if (creating && first && creating.mode === 'section') {
      const v = fromPoints(creating, first, p);
      if (valid(v)) finishCreation(v);
      return;
    }
    drag = {id: e.pointerId, handle, start: view, p, pixel: [e.clientX, e.clientY]};
    if (creating) {
      first = p;
      cursor = p;
    }
    svg.setPointerCapture(e.pointerId);
    e.preventDefault();
    redraw();
  };
  svg.onpointermove = (e) => {
    if (!drag && !(creating && first)) return;
    const p = point(e, creating || drag.start);
    if (!p) return;
    if (creating) {
      cursor = p;
      redraw();
      return;
    }
    const v = moved(drag, p);
    if (valid(v)) preview(v);
    redraw();
  };
  svg.onpointerup = (e) => {
    if (drag?.id !== e.pointerId) return;
    const d = drag;
    drag = null;
    const p = point(e, d.start) || d.p;
    if (creating) {
      if (creating.mode === 'section' && Math.hypot(e.clientX - d.pixel[0], e.clientY - d.pixel[1]) < 4) return;
      const v = fromPoints(creating, first, p);
      if (valid(v)) finishCreation(v);
      else {
        first = null;
        cursor = null;
        redraw();
      }
    } else {
      const v = e.clientX === d.pixel[0] && e.clientY === d.pixel[1] ? d.start : moved(d, p);
      commit(valid(v) ? v : d.start, false);
    }
  };
  function abort() {
    if (drag && !creating) preview(drag.start);
    stop();
    cancel();
  }
  svg.onpointercancel = abort;
  window.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && (creating || drag)) abort();
  });
  return {
    redraw,
    stop,
    abort,
    busy: () => Boolean(creating || drag),
    start(view) {
      stop();
      creating = view;
      svg.classList.add('region-creating');
      viewer.setView('top', true);
    }
  };
}
