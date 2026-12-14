import {locale, t} from './i18n.mjs';
import {setStatus} from './loading.mjs';
const palette = ['#344140', '#b4784c', '#70958a', '#8e81a3', '#ccad64', '#66869e'];
const color = (_, index) => palette[index % palette.length];
const numberFormat = new Intl.NumberFormat(locale, {maximumSignificantDigits: 12});

function element(tag, text) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  return node;
}

function dataTable({labels, series, unit}) {
  const details = element('details');
  const table = element('table');
  const summary = element('summary', t('Chart data'));
  summary.className = 'button quiet';
  details.append(summary, table);
  const header = table.createTHead().insertRow();
  for (const label of [t('Category'), ...series.map(s => s.label)]) {
    const th = element('th', label);
    th.scope = 'col';
    header.append(th);
  }
  const body = table.createTBody();
  labels.forEach((label, index) => {
    const row = body.insertRow(), th = element('th', label);
    th.scope = 'row';
    row.append(th);
    for (const s of series) row.insertCell().textContent = [numberFormat.format(s.values[index]), unit].filter(Boolean).join(' ');
  });
  return details;
}

function chartCard(root, spec, Chart) {
  const {type, title, labels, series, unit} = spec;
  const circular = type === 'pie' || type === 'doughnut';
  const card = element('section');
  card.className = 'statistics-card';
  card.append(element('h3', title));
  root.append(card);
  if (!labels.length || (circular && !series[0].values.some(v => v > 0))) {
    card.append(element('p', labels.length ? t('Total is zero.') : t('No data for this chart.')));
    if (labels.length) card.append(dataTable(spec));
    return;
  }
  const plot = element('div'), canvas = element('canvas');
  plot.className = 'statistics-plot';
  canvas.setAttribute('role', 'img');
  canvas.setAttribute('aria-label', title);
  plot.append(canvas);
  card.append(plot, dataTable(spec));
  const datasets = series.map(({label, values}, index) => ({
    label, data: values,
    backgroundColor: circular ? labels.map(color) : palette[index % palette.length],
    borderColor: circular ? '#f8f8f5' : palette[index % palette.length],
    borderWidth: type === 'line' ? 2 : circular ? 1 : 0,
    maxBarThickness: 40
  }));
  return new Chart(canvas, {
    type: type === 'grouped-bar' ? 'bar' : type,
    data: {labels, datasets},
    options: {locale,
      responsive: true, maintainAspectRatio: false, animation: false,
      font: {family: 'Geist, system-ui, sans-serif'}, color: '#41433d',
      plugins: {
        legend: {display: circular || series.length > 1, position: 'bottom',
          labels: {boxWidth: 9, boxHeight: 9}},
        tooltip: {callbacks: {label(ctx) {
          const label = circular ? ctx.label : ctx.dataset.label;
          return label + ' · ' + [numberFormat.format(ctx.raw), unit].filter(Boolean).join(' ');
        }}}
      },
      ...(circular ? {} : {scales: {
        x: {grid: {display: false}},
        y: {beginAtZero: true, grid: {color: '#deded8'}, title: {display: Boolean(unit), text: unit ?? ''}}
      }})
    }
  });
}

export function createStatisticsPanel() {
  const root = document.getElementById('statistics-charts');
  const status = document.getElementById('statistics-status'), error = document.getElementById('statistics-error');
  const picker = document.getElementById('dashboard-method');
  let key, controller, timer, lastBuild;
  const charts = [];
  function clear() {
    for (const chart of charts.splice(0)) chart.destroy();
    root.replaceChildren();
  }
  async function load(url, body, signal) {
    try {
      const response = await fetch(url, {method: 'POST', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(body), signal});
      const result = await response.json();
      if (!response.ok) throw Error(result.error?.message || t('Could not calculate statistics.'));
      const Chart = result.charts.length ? (await import('./vendor/chart.mjs')).default : null;
      if (signal.aborted) return;
      if (result.buildId !== body.buildId || result.revision !== body.revision) throw Error(t('The model revision changed.'));
      for (const spec of result.charts) {
        const chart = chartCard(root, spec, Chart);
        if (chart) charts.push(chart);
      }
      setStatus(status, t('Revision {revision}', {revision: result.revision}) + (result.charts.length ? '' : t(' · No charts for this revision.')));
    } catch (e) {
      if (signal.aborted) return;
      clear();
      setStatus(status, '');
      error.hidden = false;
      error.textContent = e.message;
    }
  }
  return {
    update(active, project, historicalRevision) {
      const buildId = project?.build?.buildId;
      const revision = historicalRevision ?? project?.revision;
      if (lastBuild !== buildId) {
        const names = project?.build?.capabilities?.dashboards ?? [];
        picker.replaceChildren(...names.map(name => new Option(name, name)));
        picker.hidden = names.length < 2;
        lastBuild = names.length ? buildId : undefined;
      }
      picker.onchange = () => this.update(active, project, historicalRevision);
      const name = picker.value;
      const next = active && buildId && name ? [project.projectId, buildId, name, revision, historicalRevision !== null].join('/') : null;
      if (next === key && (next || !active)) return;
      clearTimeout(timer);
      controller?.abort();
      key = next;
      clear();
      error.hidden = true;
      if (!next) {
        const waiting = buildId && !project.build.capabilities && !project.assemblyError && !project.build.failure;
        const message = !buildId ? t('Attach a repository to the project.')
          : project.assemblyError || project.build.failure?.message ||
            (waiting ? t('Loading repository…') : t('This repository has no dashboards.'));
        setStatus(status, active ? message : '', Boolean(active && waiting));
        return;
      }
      setStatus(status, t('Calculating statistics…'), true);
      controller = new AbortController();
      const body = {buildId, name, revision, historical: historicalRevision !== null};
      timer = setTimeout(() => void load('/api/projects/' + project.projectId + '/statistics', body, controller.signal), 100);
    }
  };
}
