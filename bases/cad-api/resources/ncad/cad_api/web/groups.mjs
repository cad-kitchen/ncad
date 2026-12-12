import {locale, t} from './i18n.mjs';
// Wire IDs stay stable across revisions. WebGL indices belong to a single manifest.
function renderTargets(meshes) {
  const targets = new Map();
  for (const body of meshes) {
    if (!body.triangleCount) continue;
    if (body.instances) {
      body.instanceIds.forEach((id, index) => targets.set(id, [body.id, index]));
    } else targets.set(body.entityId, [body.id, 0]);
  }
  return targets;
}

const compare = new Intl.Collator(locale, {numeric: true});
export function groupFieldLabel({key, label}) {
  return label ?? key;
}

export function groupFieldOptions(fields, encode) {
  return fields.map(field => new Option(groupFieldLabel(field), encode(field)));
}

export function groupChoice(value, detail, count) {
  if (value === null) return {value, label: t('Ungrouped'), title: t('Ungrouped'), count};
  let text = value;
  if (value.startsWith('"')) {
    try { text = JSON.parse(value); } catch { /* Keep the original EDN for non-JSON strings. */ }
  }
  const label = detail?.label ?? (/^[a-f0-9-]{25,}$/i.test(text) ? '…' + text.slice(-8) : text);
  return {value, label, title: [detail?.name ?? detail?.label, text].filter(Boolean).join('\n'), count};
}

export function groupCaption(label, {label: name, title, count}) {
  const text = document.createElement('span');
  text.className = 'group-name';
  text.textContent = name;
  label.title = title;
  label.append(text);
  if (count != null) {
    const total = document.createElement('span');
    total.className = 'group-count';
    total.textContent = String(count);
    label.append(total);
  }
}

export function groupIndex(groups, targets) {
  const buckets = new Map(), membershipCount = new Map();
  for (const {value, ids} of groups) {
    const members = ids.filter(id => targets.has(id));
    if (!members.length) continue;
    buckets.set(value, members);
    for (const id of members) membershipCount.set(id, (membershipCount.get(id) ?? 0) + 1);
  }
  const ungrouped = [];
  for (const id of targets.keys()) {
    if (!membershipCount.has(id)) {
      ungrouped.push(id);
      membershipCount.set(id, 1);
    }
  }
  if (ungrouped.length) buckets.set(null, ungrouped);
  return {targets, buckets, membershipCount};
}

export function hiddenInstances({targets, buckets, membershipCount}, {only, values}) {
  const hidden = new Map();
  function hide(id) {
    const [body, index] = targets.get(id);
    if (!hidden.has(body)) hidden.set(body, new Set());
    hidden.get(body).add(index);
  }
  // With ordinary checkboxes only visit the unchecked buckets.
  const counts = new Map();
  for (const value of values) {
    for (const id of buckets.get(value) ?? []) counts.set(id, (counts.get(id) ?? 0) + 1);
  }
  if (only) {
    for (const id of targets.keys()) if (!counts.has(id)) hide(id);
  } else {
    for (const [id, count] of counts) if (count === membershipCount.get(id)) hide(id);
  }
  return hidden;
}

// Map the active palette to this revision's instance indices. Later assignments win overlaps.
function groupValues({targets, buckets}, {only, values}, palette, convert) {
  const colors = new Map();
  for (const [value, setting] of palette) {
    if (only !== values.has(value)) continue;
    const style = convert(setting);
    for (const id of buckets.get(value) ?? []) {
      const [body, index] = targets.get(id);
      if (!colors.has(body)) colors.set(body, new Map());
      colors.get(body).set(index, style);
    }
  }
  return colors;
}

export function groupColors(index, prefs, palette) {
  return groupValues(index, prefs, palette, hex => Number.parseInt(hex.slice(1), 16));
}

export function createGroupsPanel({load, apply, applyColors, applyOpacity, defaultMaterial = () => undefined}) {
  const panel = document.getElementById('scene-groups'), field = document.getElementById('group-field');
  const list = document.getElementById('group-list'), status = document.getElementById('group-status');
  const reset = document.getElementById('group-reset'), viewport = document.getElementById('scene-viewport');
  const preferences = new Map();
  let scene, selected = '', index, generation = 0, ready = false;
  const palettes = new Map(), opacities = new Map();
  const pendingPaints = new Set();
  let paintFrame = 0;
  let paletteKey, rowLimit = 64;

  function restorePalette(projectId) {
    paletteKey = 'ncad.groupColors.' + projectId;
    selected = '';
    palettes.clear();
    opacities.clear();
    preferences.clear();
    try {
      const saved = JSON.parse(localStorage.getItem(paletteKey));
      for (const [fieldKey, entries] of saved?.fields ?? []) {
        const [source, key] = JSON.parse(fieldKey);
        if (source !== 'method' || typeof key !== 'string') continue;
        const colors = new Map(entries.filter(([v, hex]) => (v === null || typeof v === 'string') && /^#[0-9a-f]{6}$/i.test(hex)));
        if (colors.size) palettes.set(fieldKey, colors);
      }
      for (const [key, entries] of saved?.opacities ?? []) {
        opacities.set(key, new Map(entries.filter(([,a]) => Number.isFinite(a) && a >= 0 && a <= 1)));
      }
      if (saved?.selected) {
        const [source, key] = JSON.parse(saved.selected);
        if (source === 'method' && typeof key === 'string') selected = saved.selected;
      }
    } catch { /* An unavailable or outdated preference does not block the viewer. */ }
  }

  function storePalette() {
    try {
      if (palettes.size || opacities.size) {
        const fields = [...palettes].map(([key, colors]) => [key, [...colors]]);
        localStorage.setItem(paletteKey, JSON.stringify({selected, fields, opacities:[...opacities].map(([key, entries]) => [key,[...entries]])}));
      } else localStorage.removeItem(paletteKey);
    } catch { /* Colors still apply to this session. */ }
  }

  function paintColors() {
    const palette = palettes.get(selected);
    applyColors(index && palette ? groupColors(index, preference(), palette) : new Map());
  }

  function paintOpacity() {
    const alpha = opacities.get(selected);
    applyOpacity(index && alpha ? groupValues(index, preference(), alpha, Number) : new Map());
  }

  function schedulePaint(paint) {
    pendingPaints.add(paint);
    if (paintFrame) return;
    paintFrame = requestAnimationFrame(() => {
      paintFrame = 0;
      for (const update of pendingPaints) update();
      pendingPaints.clear();
    });
  }

  function setStyle(collection, value, setting) {
    const entries = collection.get(selected) ?? new Map();
    if ((entries.get(value) ?? null) === setting) return;
    entries.delete(value);
    if (setting != null) entries.set(value, setting);
    if (entries.size) collection.set(selected, entries);
    else collection.delete(selected);
    schedulePaint(collection === palettes ? paintColors : paintOpacity);
  }

  function preference() {
    if (!preferences.has(selected)) preferences.set(selected, {only: false, values: new Set()});
    return preferences.get(selected);
  }

  function applyFilter() {
    apply(index ? hiddenInstances(index, preference()) : new Map());
    paintColors();
    paintOpacity();
    reset.hidden = !index || !(preference().only || preference().values.size);
  }

  function showRows() {
    list.replaceChildren();
    if (!index) return;
    const prefs = preference();
    const {opacity = 1, 'model-color': baseColor = '#fcfcf7'} = defaultMaterial() ?? {};
    for (const [value, ids] of Array.from(index.buckets).slice(0, rowLimit)) {
      const row = document.createElement('div'), label = document.createElement('label');
      const check = document.createElement('input'), isolate = document.createElement('button');
      row.className = 'group-row';
      check.type = 'checkbox';
      check.checked = prefs.only === prefs.values.has(value);
      check.onchange = () => {
        if (prefs.only === check.checked) prefs.values.add(value);
        else prefs.values.delete(value);
        applyFilter();
      };
      const choice = groupChoice(value, index.details.get(value), ids.length);
      const title = choice.label;
      label.className = 'group-choice';
      label.append(check);
      groupCaption(label, choice);
      isolate.type = 'button';
      isolate.textContent = t('Only');
      isolate.setAttribute('aria-label', 'Show only ' + title);
      isolate.onclick = () => {
        preferences.set(selected, {only: true, values: new Set([value])});
        applyFilter();
        showRows();
      };
      const swatch = document.createElement('button');
      swatch.type = 'button';
      swatch.className = 'icon-button style-swatch';
      swatch.setAttribute('aria-label', 'Appearance for ' + title);
      const color = palettes.get(selected)?.get(value) ?? baseColor;
      swatch.style.setProperty('--swatch', color);
      swatch.setAttribute('aria-expanded', 'false');
      swatch.onclick = () => {
        const previous = list.querySelector('.group-style');
        const closing = previous?.parentNode === row;
        previous?.parentNode.querySelector('.style-swatch')?.setAttribute('aria-expanded', 'false');
        previous?.remove();
        if (closing) return;
        swatch.setAttribute('aria-expanded', 'true');
        const editor = document.createElement('div'), picker = document.createElement('input');
        editor.className = 'group-style';
        picker.type = 'color';
        picker.setAttribute('aria-label', 'Color for ' + title);
        picker.value = palettes.get(selected)?.get(value) ?? baseColor;
        const previewColor = () => {
          setStyle(palettes, value, picker.value);
          swatch.style.setProperty('--swatch', picker.value);
        };
        picker.oninput = previewColor;
        picker.onchange = () => {
          previewColor();
          storePalette();
        };
        const label = document.createElement('label'), slider = document.createElement('input');
        slider.type = 'range'; slider.min = 0; slider.max = 100;
        slider.value = Math.round((opacities.get(selected)?.get(value) ?? opacity) * 100);
        slider.setAttribute('aria-label', 'Opacity for ' + title);
        const output = document.createElement('output');
        const showOpacity = () => {
          output.value = slider.value + '%';
          slider.setAttribute('aria-valuetext', output.value);
        };
        showOpacity();
        const previewOpacity = () => {
          showOpacity();
          setStyle(opacities, value, slider.valueAsNumber / 100);
        };
        slider.oninput = previewOpacity;
        slider.onchange = () => {
          previewOpacity();
          storePalette();
        };
        label.append(t('Opacity'), slider, output);
        const clear = document.createElement('button');
        clear.type = 'button'; clear.textContent = t('Reset');
        clear.onclick = () => {
          setStyle(palettes, value, null); setStyle(opacities, value, null);
          storePalette();
          showRows();
        };
        editor.append(picker, label, clear);
        row.append(editor);
      };
      row.append(swatch, label, isolate);
      list.append(row);
    }
    if (index.buckets.size > rowLimit) {
      const more = document.createElement('button');
      more.type = 'button';
      more.textContent = t('Show more');
      more.onclick = () => { rowLimit += 64; showRows(); };
      list.append(more);
    }
  }

  // Cache even in-flight requests so reopening the panel or quickly switching keys shares the work.
  function cached(current, key, read) {
    if (!current.cache.has(key)) {
      current.cache.set(key, read().catch(error => { current.cache.delete(key); throw error; }));
    }
    return current.cache.get(key);
  }

  function indexFor(current, source, key) {
    return cached(current, JSON.stringify([source,key]), async () => {
      const {groups} = await load(current.revision, {source,key});
      current.targets ??= renderTargets(current.meshes);
      return {
        ...groupIndex(groups.sort((a,b) => compare.compare(a.value,b.value)), current.targets),
        details: new Map(groups.map(group => [group.value, group]))
      };
    });
  }

  async function refresh() {
    const token = ++generation, current = scene;
    ready = false;
    index = undefined;
    list.replaceChildren();
    reset.hidden = true;
    const filtering = selected && (preference().only || preference().values.size > 0);
    viewport.toggleAttribute('data-filter-pending', Boolean(filtering || palettes.has(selected) || opacities.has(selected)));
    if (!filtering) apply(new Map());
    applyColors(new Map());
    applyOpacity(new Map());
    if (!current || (!panel.open && !selected)) return;
    status.textContent = t('Loading groups…');
    try {
      const {fields} = await cached(current, '', () => load(current.revision));
      if (token !== generation) return;
      field.replaceChildren(new Option(t('None'), ''), ...groupFieldOptions(fields, ({source,key}) => JSON.stringify([source,key])));
      if (selected && !Array.from(field.options).some(option => option.value === selected)) {
        selected = '';
        apply(new Map());
      }
      field.value = selected;
      if (selected) {
        const [source, key] = JSON.parse(selected);
        const nextIndex = await indexFor(current, source, key);
        if (token !== generation) return;
        index = nextIndex;
        applyFilter();
        showRows();
      }
      ready = true;
      status.textContent = !fields.length ? t('No grouping fields in this revision.')
        : selected && !index.buckets.size ? t('No visible bodies in this revision.') : '';
    } catch (error) {
      if (token !== generation) return;
      index = undefined;
      apply(new Map());
      status.textContent = t('Could not load groups.') + ' ' + error.message;
    } finally {
      if (token === generation) viewport.removeAttribute('data-filter-pending');
    }
  }

  panel.ontoggle = () => {
    if (!panel.open) return;
    if (ready) showRows();
    else void refresh();
  };
  field.onchange = () => {
    selected = field.value;
    storePalette();
    rowLimit = 64;
    void refresh();
  };
  reset.onclick = () => {
    preferences.delete(selected);
    applyFilter();
    showRows();
  };
  return {
    async fields() { return scene ? (await cached(scene, '', () => load(scene.revision))).fields : []; },
    async values(source,key) {
      if (!scene) return [];
      const {buckets, details} = await indexFor(scene, source, key);
      return [...buckets].map(([value, ids]) => groupChoice(value, details.get(value), ids.length));
    },
    filter() {
      if (!selected) return [];
      const [source,key]=JSON.parse(selected), {only,values}=preference();
      return only || values.size ? [{source,key,[only?'include':'exclude']:[...values]}] : [];
    },
    snapshot() {
      const {only, values} = preference();
      return {field:selected ? JSON.parse(selected) : null, only, values:[...values],
        colors:[...(palettes.get(selected) ?? [])], opacity:[...(opacities.get(selected) ?? [])]};
    },
    restore({field, only, values, colors, opacity}) {
      selected = field ? JSON.stringify(field) : '';
      preferences.set(selected, {only, values:new Set(values)});
      for (const [collection, entries] of [[palettes, colors], [opacities, opacity]]) {
        if (entries.length) collection.set(selected, new Map(entries));
        else collection.delete(selected);
      }
      storePalette();
      rowLimit = 64;
      return refresh();
    },
    setScene(projectId, revision, meshes) {
      if (scene?.projectId !== projectId) restorePalette(projectId);
      scene = {projectId, revision, meshes, cache: new Map()};
      void refresh();
    }
  };
}
