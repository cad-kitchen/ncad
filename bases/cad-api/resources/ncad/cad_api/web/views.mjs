import {t} from './i18n.mjs';
import {groupCaption, groupChoice, groupFieldLabel, groupFieldOptions} from './groups.mjs';
import {createRegionEditor} from './view-region.mjs';

const el = (id) => document.getElementById(id);
export function viewId() {
  // randomUUID is only available in secure contexts; the home dashboard also runs over LAN HTTP.
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

export function createViews({viewer, groups, read, write, changed, beforeSelect, showModel}) {
  const form = el('drawing-form'),
    picker = form.elements.view,
    style = form.elements.style;
  const paperKeys = ['text-height-mm', 'tick-length-mm', 'arrow-length-mm', 'text-width-factor'];
  const scaleMenu = el('view-scale'), customScale = el('custom-scale');
  const scaleButtons = scaleMenu.querySelectorAll('[data-scale]');
  let scale;
  let defaults = {style:'gost', scale:null, 'show-boundary':false, 'paper-style':{}};
  const standardViews = new Map();
  const overrides = () => current() ?? standardViews.get(picker.value) ?? {};
  let methods = [], hasGroups = false;
  function method() {
    const preferred = overrides().method ?? current()?.mode ?? (picker.value === 'top' ? 'top' : 'section');
    return methods.includes(preferred) ? preferred : methods[0];
  }
  function paperSettings() {
    const saved = overrides();
    const {style, scale, 'show-boundary': boundary} = {...defaults, ...saved};
    return {style, scale, 'show-boundary':boundary,
      'paper-style': {...defaults['paper-style'], ...saved['paper-style']}};
  }
  const records = new Map(),
    properties = el('view-properties'),
    filters = el('view-groups');
  const undo = [], redo = [];
  const undoButton = el('undo-view-edit'), redoButton = el('redo-view-edit');
  const feedback = el('view-feedback'),
    message = feedback.querySelector('span'),
    retry = feedback.querySelector('button');
  let loaded = false,
    loading = false,
    adding = false,
    sequence = 0,
    revision;
  const active = () => records.get(picker.value);
  const current = () => {
    const record = active();
    return record?.preset ? undefined : record?.view;
  };
  function notice(text = '', action, label = t('Retry')) {
    message.textContent = text;
    retry.hidden = !action;
    retry.textContent = label;
    retry.onclick = action;
  }
  function options(selected) {
    const choices = [...records.values()].map(rec => new Option(rec.preset ? t(rec.view.name) : rec.view.name, rec.id));
    picker.replaceChildren(...choices);
    picker.disabled = choices.length === 0;
    if (records.has(selected)) picker.value = selected;
    else if (choices.length) picker.selectedIndex = 0;
    else picker.add(new Option(t('No views'), ''));
  }
  async function load() {
    if (loaded || loading) return;
    loading = true;
    try {
      const {defaults, views} = await read();
      for (const preset of defaults) {
        records.set(preset.id, {id: preset.id, view: preset, saved: preset, version: 0, preset: true});
      }
      for (const row of views) records.set(row.id, {...row, view: {filters: [], ...row.view}, saved: row.view});
      loaded = true;
      options(picker.value);
      sync();
      changed();
      notice();
    } catch (error) {
      notice(error.message, load);
    } finally {
      loading = false;
      creationButtons();
    }
  }
  function creationButtons() {
    for (const id of ['new-top-view', 'new-section']) el(id).disabled = !loaded || !viewer || revision == null;
  }
  function historyBlocked() {
    return region?.busy() || [...records.values()].some(rec => rec.saving || rec.saveFailed);
  }
  function historyButtons() {
    const blocked = historyBlocked();
    undoButton.disabled = blocked || !undo.length;
    redoButton.disabled = blocked || !redo.length;
  }
  function rememberEdit(id, before, after) {
    undo.push({id, before, after});
    if (undo.length > 50) undo.shift();
    redo.length = 0;
  }
  function forgetEdits(id) {
    for (const stack of [undo, redo]) {
      for (let i = stack.length - 1; i >= 0; i--) {
        if (stack[i].id === id) stack.splice(i, 1);
      }
    }
  }
  async function save(rec) {
    if (rec.saving) return;
    rec.saving = true;
    rec.saveFailed = false;
    historyButtons();
    try {
      while (rec.want !== rec.saved) {
        const view = rec.want;
        const row = await write({id: rec.id, expectedVersion: rec.version, view});
        rec.saved = view;
        rec.version = row.version;
        if (!view) {
          records.delete(rec.id);
          options(picker.value);
          sync();
          changed();
        }
      }
      if (!adding && (!active() || active() === rec)) notice();
    } catch (error) {
      rec.saveFailed = true;
      const conflict = error.message.includes('another session');
      notice(
        error.message,
        conflict
          ? async () => {
              try {
                const {views} = await read(),
                  row = views.find((v) => v.id === rec.id);
                if (row) records.set(row.id, {...row, view: {filters: [], ...row.view}, saved: row.view});
                else records.delete(rec.id);
                forgetEdits(rec.id);
                options(picker.value);
                sync();
                changed();
                historyButtons();
                notice();
              } catch (e) {
                notice(e.message, () => save(rec));
              }
            }
          : () => save(rec),
        conflict ? t('Reload saved view') : t('Retry')
      );
    } finally {
      rec.saving = false;
      historyButtons();
    }
  }
  function edit(view, {persist = true, controls = true, remember = true} = {}) {
    const rec = active();
    if (!rec || rec.want === null) return;
    rec.view = view;
    if (controls) sync();
    else region?.redraw();
    changed(!persist);
    if (persist) {
      const before = rec.want ?? rec.saved;
      if (JSON.stringify(before) === JSON.stringify(view)) {
        historyButtons();
        return;
      }
      if (remember) rememberEdit(rec.id, before, view);
      rec.want = view;
      void save(rec);
    }
  }

  function travel(from, to, target) {
    if (!from.length || historyBlocked()) return false;
    const entry = from.pop(), view = entry[target];
    let rec = records.get(entry.id);
    to.push(entry);
    if (view) {
      if (!rec) {
        rec = {id:entry.id, view, version:0, saved:null};
        records.set(rec.id, rec);
      }
      options(rec.id);
      edit(view, {remember:false});
    } else {
      rec.want = null;
      void save(rec);
    }
    return true;
  }
  undoButton.onclick = () => travel(undo, redo, 'before');
  redoButton.onclick = () => travel(redo, undo, 'after');
  window.addEventListener('keydown', event => {
    if (event.defaultPrevented || event.altKey || !(event.metaKey || event.ctrlKey)
      || (event.target instanceof Element && event.target.closest('input, textarea, select, [contenteditable]'))
      || document.querySelector('dialog[open]') || (el('model-view').hidden && el('drawing-view').hidden)) return;
    const key = event.key.toLowerCase();
    if ((key === 'z' && !event.shiftKey && travel(undo, redo, 'before'))
      || ((key === 'y' || (key === 'z' && event.shiftKey)) && travel(redo, undo, 'after'))) event.preventDefault();
  });
  function endMode() {
    adding = false;
    el('cancel-region').hidden = true;
    notice();
    historyButtons();
  }
  const region =
    viewer &&
    createRegionEditor(el('view-region'), viewer, {
      getView: current,
      preview(view) {
        edit(view, {persist: false, controls: false});
        historyButtons();
      },
      cancel: endMode,
      commit(view, created) {
        endMode();
        if (created) {
          const id = viewId(),
            rec = {id, view, version: 0, saved: null};
          records.set(id, rec);
          options(id);
        }
        edit(view);
      }
    });
  function start(mode) {
    beforeSelect?.();
    showModel();
    const [low, high] = viewer.bounds(),
      margin = Math.max(1, (high[2] - low[2]) * 0.05);
    const top = high[2] + margin,
      bottom = low[2] - margin;
    const name = mode === 'top' ? t('View') : t('Section');
    let n = 1;
    const names = new Set([...records.values()].map((r) => r.view?.name));
    while (names.has(name + ' ' + n)) n++;
    const view = {mode, method: methods.includes(mode) ? mode : methods[0], name: name + ' ' + n, filters: []};
    if (mode === 'top') view.window = {x: 0, y: 0, width: 1, height: 1, top, depth: top - bottom};
    else {
      view.section = {
        top,
        bottom,
        look: 'left',
        line: [
          [0, 0],
          [1, 0]
        ]
      };
      view.depth = Math.max(1, top - bottom);
    }
    adding = true;
    el('cancel-region').hidden = false;
    region.start(view);
    historyButtons();
    notice(mode === 'top' ? t('Drag a rectangle on the model.') : t('Pick the two ends of the cutting line.'));
  }

  async function showFilters() {
    const ticket = ++sequence,
      view = current();
    if (!view || !filters.open) return;
    const list = el('view-filter-rules'),
      field = el('view-filter-field');
    try {
      const available = await groups.fields();
      const sets = await Promise.all(view.filters.map(rule =>
        available.some(f => f.source === rule.source && f.key === rule.key)
          ? groups.values(rule.source, rule.key) : []));
      if (ticket !== sequence) return;
      const old = field.value;
      field.replaceChildren(...groupFieldOptions(available, ({source,key}) => JSON.stringify({source,key})));
      if ([...field.options].some((o) => o.value === old)) field.value = old;
      el('view-add-filter').disabled = !available.length;
      list.replaceChildren();
      view.filters.forEach((rule, i) => {
        const mode = rule.exclude ? 'exclude' : 'include',
          chosen = new Set(rule[mode]);
        const box = document.createElement('fieldset'),
          title = document.createElement('legend');
        box.className = 'view-rule';
        const fieldInfo = available.find(({source, key}) => rule.source === source && rule.key === key) ?? rule;
        const name = document.createElement('span'), status = document.createElement('span');
        name.textContent = groupFieldLabel(fieldInfo);
        status.className = 'read-only';
        const remove = document.createElement('button');
        remove.type = 'button';
        remove.textContent = t('Remove');
        remove.onclick = () => edit({...current(), filters: current().filters.filter((_, index) => index !== i)});
        remove.setAttribute('aria-label', t('Remove filter for {field}', {field: name.textContent}));
        title.append(name, status, remove);
        box.append(title);
        const choices = document.createElement('div');
        choices.className = 'view-rule-values';
        const byValue = new Map(sets[i].map(choice => [choice.value, choice]));
        for (const value of chosen) if (!byValue.has(value)) byValue.set(value, groupChoice(value));
        const values = [...byValue.values()];
        if (values.length > 8) choices.classList.add('group-choice-list');
        const showCount = () => {
          status.textContent = t(mode === 'exclude' ? '{count} of {total} hidden' : '{count} of {total} selected',
            {count: chosen.size, total: values.length});
        };
        showCount();
        let search;
        if (values.length > 12) {
          search = document.createElement('input');
          search.type = 'search';
          search.placeholder = t('Find a group');
          search.setAttribute('aria-label', t('Find a group'));
          box.append(search);
        }
        function showValues(limit) {
          choices.replaceChildren();
          const query = search?.value.trim().toLowerCase();
          const matching = query ? values.filter(choice => (choice.label + '\n' + choice.title).toLowerCase().includes(query)) : values;
          for (const choice of matching.slice(0, limit)) {
            const {value} = choice;
            const label = document.createElement('label'),
              check = document.createElement('input');
            label.className = 'group-choice';
            check.type = 'checkbox';
            check.checked = chosen.has(value);
            label.append(check);
            groupCaption(label, choice);
            choices.append(label);
            check.onchange = () => {
              if (check.checked) chosen.add(value);
              else chosen.delete(value);
              showCount();
              edit(
                {
                  ...current(),
                  filters: current().filters.map((r, j) => (i === j ? {...r, [mode]: [...chosen]} : r))
                },
                {controls: false}
              );
            };
          }
          if (matching.length > limit) {
            const more = document.createElement('button');
            more.type = 'button';
            more.textContent = t('Show more');
            more.onclick = () => showValues(limit + 80);
            choices.append(more);
          }
        }
        if (search) search.oninput = () => showValues(80);
        showValues(80);
        box.append(choices);
        list.append(box);
      });
    } catch (error) {
      if (ticket === sequence) notice(error.message, showFilters);
    }
  }
  function sync() {
    const view = current(),
      section = !view?.plane && view?.mode === 'section';
    properties.hidden = !view;
    filters.hidden = !view || (!hasGroups && !view.filters.length);
    if (!view) filters.open = false;
    el('view-filter-count').textContent = view?.filters.length ? ' (' + view.filters.length + ')' : '';
    el('delete-view').disabled = !active();
    el('fit-drawing').disabled = !active();
    el('section-offset-label').hidden = !active()?.preset || picker.value === 'top';
    el('view-method').disabled = !active();
    el('view-method').value = active() ? method() : '';
    const settings = paperSettings();
    style.value = settings.style;
    el('view-boundary').checked = settings['show-boundary'];
    scale = settings.scale;
    scaleMenu.hidden = !active();
    el('use-project-drawing-defaults').disabled = !active();
    el('scale-value').textContent = scale == null ? t('Auto') : '1:' + scale;
    el('scale-description').textContent = scale == null
      ? t('Auto fits the view within 135 mm on paper.')
      : t('1 mm on paper represents {scale} mm in the model.', {scale});
    for (const button of scaleButtons) {
      button.setAttribute('aria-pressed', String(button.dataset.scale === String(scale ?? '')));
    }
    for (const key of ['font-family', ...paperKeys]) form.elements[key].value = settings['paper-style']?.[key] ?? '';
    if (view) {
      picker.selectedOptions[0].textContent = view.name;
      el('view-name').value = view.name;
      for (const id of ['view-top', 'view-depth']) el(id).closest('label').hidden = Boolean(view.plane);
      if (!view.plane) {
        el('view-top').value = (section ? view.section : view.window).top;
        el('view-depth').value = section ? view.depth : view.window.depth;
      }
      el('view-bottom-label').hidden = el('flip-section').hidden = !section;
      if (section) el('view-bottom').value = view.section.bottom;
    }
    region?.redraw();
    void showFilters();
  }
  for (const [id, mode] of [
    ['new-top-view', 'top'],
    ['new-section', 'section']
  ])
    el(id).onclick = () => { el('view-actions').open = false; start(mode); };
  el('cancel-region').onclick = () => region.abort();
  picker.onchange = () => {
    region?.stop();
    endMode();
    sync();
    changed();
  };
  function changeAppearance(update) {
    if (!active()) return;
    const settings = update(overrides());
    notice();
    if (current()) edit(settings);
    else {
      standardViews.set(picker.value, settings);
      sync();
      changed();
    }
  }
  function applyScale(value) {
    changeAppearance(view => ({...view, scale:value ?? null}));
    scaleMenu.open = false;
    scaleMenu.querySelector('summary').focus();
  }
  scaleMenu.querySelector('summary').onclick = () => {
    customScale.setCustomValidity('');
    customScale.value = scale ?? '';
  };
  scaleMenu.ontoggle = () => { if (!scaleMenu.open) customScale.setCustomValidity(''); };
  for (const button of scaleButtons) {
    button.onclick = () => applyScale(button.dataset.scale ? Number(button.dataset.scale) : undefined);
  }
  function applyCustomScale() {
    const text = customScale.value.trim().replace(/^1\s*:\s*/, '').replace(',', '.');
    const value = Number(text);
    if (!/^(?:\d+(?:\.\d*)?|\.\d+)(?:e[+-]?\d+)?$/i.test(text) || !Number.isFinite(value) || value <= 0) {
      customScale.setCustomValidity(t('Enter a positive scale denominator, for example 55.'));
      customScale.reportValidity();
      return;
    }
    applyScale(value);
  }
  customScale.oninput = () => customScale.setCustomValidity('');
  customScale.onkeydown = event => {
    if (event.key === 'Enter') { event.preventDefault(); applyCustomScale(); }
  };
  el('apply-scale').onclick = applyCustomScale;
  style.onchange = () => changeAppearance(view => ({...view, style:style.value}));
  el('view-method').onchange = e => {
    const value = e.target.value.trim();
    if (!value) return sync();
    changeAppearance(view => ({...view, method: value}));
  };
  el('view-boundary').onchange = event => {
    const checked = event.target.checked;
    changeAppearance(view => ({...view, 'show-boundary':checked}));
  };
  for (const key of ['font-family', ...paperKeys]) form.elements[key].onchange = event => {
    const input = event.target, numeric = key !== 'font-family';
    if (numeric && (input.validity.badInput || (input.value && !(input.valueAsNumber > 0)))) {
      sync();
      notice(t('Enter a positive number or leave the field empty to use the project default.'));
      return;
    }
    changeAppearance(view => {
      const paper = {...view['paper-style']};
      if (input.value) paper[key] = numeric ? input.valueAsNumber : input.value;
      else delete paper[key];
      return {...view, 'paper-style':paper};
    });
  };
  el('use-project-drawing-defaults').onclick = () => {
    changeAppearance(({style, scale, 'paper-style':paper, 'show-boundary':boundary, ...view}) => view);
  };
  form.elements.offset.onchange = changed;
  form.onsubmit = (e) => e.preventDefault();
  el('view-name').onchange = (e) => {
    const name = e.target.value.trim();
    if (!name) {
      sync();
      return;
    }
    edit({...current(), name});
  };
  for (const key of ['top', 'bottom', 'depth'])
    el('view-' + key).onchange = (e) => {
      const value = e.target.valueAsNumber,
        v = current();
      if (!Number.isFinite(value) || Math.abs(value) > 1e9 || (key === 'depth' && (value < 0.01 || value > 1e7))) {
        sync();
        notice(t('Enter a valid distance in millimetres.'));
        return;
      }
      if (v.mode === 'top') edit({...v, window: {...v.window, [key]: value}});
      else if (key === 'depth') edit({...v, depth: value});
      else {
        const section = {...v.section, [key]: value};
        if (section.top - section.bottom < 0.01 || section.top - section.bottom > 1e7) {
          sync();
          notice(t('Top must be above bottom within the supported drawing height.'));
          return;
        }
        edit({...v, section});
      }
    };
  el('flip-section').onclick = () => {
    const v = current();
    edit({...v, section: {...v.section, look: v.section.look === 'left' ? 'right' : 'left'}});
  };
  el('delete-view').onclick = () => {
    const rec = active();
    if (!rec || rec.want === null || !window.confirm(t('Delete {name}?', {name: rec.view.name}))) return;
    el('view-actions').open = false;
    if (!rec.preset) rememberEdit(rec.id, rec.want ?? rec.saved, null);
    rec.want = null;
    // Keep the record available if deletion fails.
    void save(rec);
  };
  filters.ontoggle = () => void showFilters();
  el('view-add-filter').onclick = () => {
    const value = el('view-filter-field').value;
    if (!value) return;
    const rule = JSON.parse(value),
      v = current();
    if (v.filters.some((r) => r.key === rule.key && r.source === rule.source)) return;
    edit({...v, filters: [...v.filters, {...rule, include: []}]});
  };
  el('view-copy-filter').onclick = () => edit({...current(), filters: groups.filter()});
  creationButtons();
  return {
    load,
    current,
    method,
    paperSettings,
    setCapabilities(capabilities) {
      methods = capabilities?.views ?? [];
      hasGroups = Boolean(capabilities?.groups.length);
      el('view-method').replaceChildren(...methods.map(name => new Option(name, name)));
      sync();
    },
    setDefaults(drawing) { defaults = drawing; sync(); },
    redraw: () => region?.redraw(),
    cancelInteraction() { if (region?.busy()) region.abort(); },
    scene(rev) {
      revision = rev;
      creationButtons();
      region?.redraw();
      void showFilters();
    }
  };
}
