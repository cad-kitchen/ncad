import {t} from './i18n.mjs';

const byId = id => document.getElementById(id);
const endpoint = id => '/api/projects/' + id;
const projectPage = id => '/projects/' + id;
let workspace;
let pendingRequests = 0, loadingTimer;
const appLoading = byId('app-loading');

function showError(id, message = '') {
  const target = byId(id);
  target.textContent = message;
  target.hidden = !message;
}

let writeToken, tokenRequest;
function askWriteToken() {
  if (tokenRequest) return tokenRequest;
  const dialog = byId('write-token-dialog');
  const input = byId('write-token');
  dialog.returnValue = '';
  tokenRequest = new Promise(resolve => {
    dialog.addEventListener('close', () => {
      const token = dialog.returnValue === 'save' ? input.value.trim() : '';
      input.value = '';
      tokenRequest = undefined;
      resolve(token);
    }, {once:true});
    dialog.showModal();
    input.focus();
  });
  return tokenRequest;
}

async function request(url, body) {
  if (++pendingRequests === 1) loadingTimer = setTimeout(() => { appLoading.hidden = false; }, 140);
  try {
    const options = body === undefined ? {} : {
      method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)
    };
    const write = body !== undefined && !/\/(groups|drawing|statistics|specifications)(?:\?|$)/.test(url);
    if (write && writeToken) options.headers.Authorization = 'Bearer ' + writeToken;
    let response = await fetch(url, options);
    if (write && response.status === 401) {
      writeToken = await askWriteToken();
      if (writeToken) {
        options.headers.Authorization = 'Bearer ' + writeToken;
        response = await fetch(url, options);
        if (response.status === 401) writeToken = undefined;
      }
    }
    if (!response.ok) {
      const data = await response.json();
      throw Object.assign(Error(data.error?.message || t('The server could not complete the request.')),
        {status: response.status, code: data.error?.code});
    }
    return response;
  } finally {
    if (--pendingRequests === 0) {
      clearTimeout(loadingTimer);
      appLoading.hidden = true;
    }
  }
}

const projectForm = byId('project-form');
byId('settings-nav').addEventListener('click', event => {
  if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button !== 0) return;
  const draft = projectForm?.elements.name.value || projectForm?.elements.description.value || workspace?.hasUnsavedChanges();
  if (draft && !window.confirm(t('Discard unsaved changes and open settings?'))) event.preventDefault();
});

projectForm?.addEventListener('submit', async event => {
  event.preventDefault();
  const submit = event.submitter;
  submit.disabled = true;
  showError('project-error');
  try {
    const data = Object.fromEntries(new FormData(projectForm));
    const response = await request('/api/projects', data);
    location.assign(projectPage((await response.json()).projectId));
  } catch (error) {
    showError('project-error', error.message);
  } finally {
    submit.disabled = false;
  }
});

document.querySelector('.project-index')?.addEventListener('click', event => {
  const row = event.target.closest('[data-row-href]');
  if (row && !event.target.closest('a') && !window.getSelection()?.toString()) location.assign(row.dataset.rowHref);
});

try {
  const ui = {byId, request, showError, endpoint};
  if (document.body.dataset.screen === 'dashboard') {
    (await import('./system.mjs')).mountDashboard();
  } else if (document.body.dataset.screen === 'api') {
    (await import('./system.mjs')).mountApi();
  } else if (document.body.dataset.screen === 'settings') {
    const {mountPreferences} = await import('./editor-preferences.mjs');
    mountPreferences(byId('general-settings-form'));
  } else if (document.body.dataset.screen === 'project') {
    const {mountProject} = await import('./project.mjs');
    workspace = mountProject(ui);
    await import('./datastar.js');
  } else if (['repositories', 'repository'].includes(document.body.dataset.screen)) {
    const {mountRepositories} = await import('./repositories.mjs');
    await mountRepositories(ui);
  }
} catch (error) {
  showError('startup-error', error.message);
}
