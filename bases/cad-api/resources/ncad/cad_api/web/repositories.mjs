export async function mountRepositories({byId, request, showError}) {
  const repository = byId('repository-detail');
  if (!repository) {
    const dialog = byId('repository-settings-dialog'), form = byId('repository-form');
    byId('new-repository').onclick = () => {
      form.reset();
      showError('repository-dialog-error');
      dialog.showModal();
    };
    byId('cancel-repository').onclick = byId('close-repository-dialog').onclick = () => dialog.close();
    form.onsubmit = async event => {
      event.preventDefault();
      const button = byId('save-repository-settings');
      button.disabled = true;
      showError('repository-dialog-error');
      try {
        const {name, httpsToken, ...gitSource} = Object.fromEntries(new FormData(form));
        const repo = await (await request('/api/repositories', {name, gitSource, httpsToken})).json();
        location.assign('/repositories/' + repo.repositoryId);
      } catch (error) {
        showError('repository-dialog-error', error.message);
      } finally {
        button.disabled = false;
      }
    };
    return;
  }

  const id = repository.dataset.repositoryId, base = '/repositories/' + id;
  const syncButton = byId('repository-sync');
  async function sync(body, button, errorId) {
    button.disabled = true;
    showError(errorId);
    try {
      await request('/api/repositories/' + id + '/sync', body);
      location.assign(base);
    } catch (error) {
      showError(errorId, error.message);
    } finally {
      button.disabled = false;
    }
  }
  syncButton.onclick = () => sync({}, syncButton, 'repository-error');

  const tokenDialog = byId('repository-token-dialog');
  if (tokenDialog) {
    const form = byId('repository-token-form');
    byId('change-repository-token').onclick = () => {
      showError('repository-token-error');
      tokenDialog.showModal();
    };
    byId('cancel-repository-token').onclick = () => tokenDialog.close();
    tokenDialog.onclose = () => form.reset();
    form.onsubmit = event => {
      event.preventDefault();
      const body = Object.fromEntries(new FormData(form));
      void sync(body, form.querySelector('button[type="submit"]'), 'repository-token-error');
    };
  }

  let editor, pending;
  async function highlight() {
    const host = byId('repository-editor');
    if (!host) return;
    const {mountEditor} = await import('./editor.mjs');
    if (!host.isConnected) return;
    const source = host.textContent;
    host.replaceChildren();
    editor = mountEditor(host, source, {plain: !host.dataset.clojure, sections: true, label: byId('repository-preview').dataset.file});
  }

  async function navigate(url, push) {
    pending?.abort();
    const controller = new AbortController();
    pending = controller;
    const preview = byId('repository-preview');
    preview.setAttribute('aria-busy', 'true');
    showError('repository-error');
    try {
      const response = await fetch(url, {headers:{'X-nCAD-Preview':repository.dataset.commit}, signal:controller.signal});
      if (!response.ok) throw Error((await response.json()).error.message);
      const html = await response.text();
      if (controller.signal.aborted) return;
      const template = document.createElement('template');
      template.innerHTML = html;
      const next = template.content.firstElementChild;
      if (next?.id !== 'repository-preview') {
        location.assign(url);
        return;
      }
      editor?.destroy();
      editor = null;
      preview.replaceWith(next);
      const selected = repository.querySelector('.repo-tree [aria-current]');
      selected?.removeAttribute('aria-current');
      const link = repository.querySelector('.repo-tree [data-file="' + CSS.escape(next.dataset.file) + '"]');
      link?.setAttribute('aria-current', 'page');
      for (let folder = link?.closest('details'); folder; folder = folder.parentElement.closest('details')) folder.open = true;
      if (push) history.pushState(null, '', url);
      await highlight();
      if (url.hash) document.getElementById(decodeURIComponent(url.hash.slice(1)))?.scrollIntoView();
    } catch (error) {
      if (!controller.signal.aborted) showError('repository-error', error.message);
    } finally {
      if (pending === controller) byId('repository-preview').removeAttribute('aria-busy');
    }
  }

  repository.addEventListener('click', event => {
    const link = event.target.closest('a[href]');
    if (!link || event.button || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
    const url = new URL(link.href);
    if (url.origin !== location.origin || url.pathname !== base || !url.searchParams.has('file')) return;
    if (url.hash && url.search === location.search) return;
    event.preventDefault();
    void navigate(url, true);
  });
  window.addEventListener('popstate', () => { void navigate(new URL(location.href), false); });
  await highlight();
}
