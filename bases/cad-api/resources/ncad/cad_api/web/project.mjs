import {t} from './i18n.mjs';
import {mountWorkspace} from './workspace.mjs';
import {mountJournal} from './journal.mjs';

export function mountProject({byId, request, showError, endpoint}) {
  let project = JSON.parse(byId('initial-project').textContent);
  const workspace = mountWorkspace({projectId:project.projectId, endpoint, request, showError});
  const journal = mountJournal(project.projectId, request, showError);
  workspace.update(project);

  window.ncadDashboard = {
    update(model, position) {
      if (!Number.isInteger(model.revision)) return;
      journal.update(position);
      // Read the reactive values once. Workspace compares this frame with the previous one.
      const frame = JSON.parse(JSON.stringify(model));
      if (frame.revision < project.revision) return;
      if (frame.settings.version < project.settings.version) frame.settings = project.settings;
      project = {...project, ...frame, assemblyError: frame.assemblyError, build: frame.build};
      workspace.update(project);
    }
  };

  const dialog = byId('project-settings-dialog');
  const content = byId('project-settings-content');
  const base = endpoint(project.projectId);
  let loading = 0;
  byId('open-project-settings').onclick = async () => {
    const ticket = ++loading;
    showError('project-settings-error');
    content.textContent = t('Loading defaults…');
    dialog.showModal();
    try {
      const html = await (await request('/ui/projects/' + project.projectId + '/settings')).text();
      if (loading === ticket) content.innerHTML = html;
    } catch (error) {
      if (loading !== ticket) return;
      content.replaceChildren();
      showError('project-settings-error', error.message);
    }
  };
  byId('close-project-settings').onclick = () => dialog.close();
  dialog.onchange = event => {
    if (event.target.id !== 'attachment-select') return;
    const {branch, commit} = event.target.selectedOptions[0].dataset;
    byId('latest-project-repository').textContent = branch + ' · ' + commit;
  };

  async function attach(form) {
    const option = form.elements.repository.selectedOptions[0];
    const build = await (await request(base + '/repository',
      {repositoryId: option.value, commit: option.dataset.commit})).json();
    project = {...project, build, assemblyError:undefined};
    form.querySelector('button').textContent = t('Reattach');
    workspace.update(project);
  }

  async function save(form) {
    const fields = form.elements;
    const scale = fields.scale.value === '' ? null : fields.scale.valueAsNumber;
    const keys = ['text-width-factor', 'text-height-mm', 'tick-length-mm', 'arrow-length-mm'];
    const paper = Object.fromEntries(keys.map(key => [key, fields[key].valueAsNumber]));
    if (scale === 0 || !Object.values(paper).every(value => value > 0)) {
      throw Error(t('Scale and paper dimensions must be positive.'));
    }
    const settings = {
      scene:{'model-color':fields['model-color'].value, 'background-color':fields['background-color'].value,
        opacity:fields.opacity.valueAsNumber / 100},
      drawing:{style:fields.style.value, scale, 'show-boundary':fields['show-boundary'].checked,
        'paper-style':{...paper, 'font-family':fields['font-family'].value}}
    };
    const status = form.querySelector('[role=status]');
    status.textContent = t('Saving…');
    try {
      const saved = await (await request(base + '/settings',
        {expectedVersion:Number(form.dataset.version), settings})).json();
      form.dataset.version = saved.version;
      if (saved.version >= project.settings.version) {
        project = {...project, settings:saved};
        workspace.update(project);
      }
      status.textContent = t('Saved');
    } catch (error) {
      status.textContent = '';
      throw error;
    }
  }

  dialog.onsubmit = async event => {
    event.preventDefault();
    const form = event.target;
    if (form.inert) return;
    const attaching = form.id === 'attachment-form';
    const errorId = attaching ? 'attachment-error' : 'project-settings-error';
    showError(errorId);
    form.inert = true;
    try {
      if (attaching) await attach(form);
      else await save(form);
    } catch (error) {
      if (form.isConnected) showError(errorId, error.message);
    } finally { form.inert = false; }
  };
  return workspace;
}
