import {t} from './i18n.mjs';

const storageKey = 'ncad.editor';
const defaults = {fontSize:13, wrap:'auto', fold:'never'};

export function readEditorPreferences() {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey)) ?? {};
    return {
      fontSize: Number.isInteger(saved.fontSize) && saved.fontSize >= 10 && saved.fontSize <= 32
        ? saved.fontSize : defaults.fontSize,
      wrap: ['on','off'].includes(saved.wrap) ? saved.wrap : defaults.wrap,
      fold: ['always','large'].includes(saved.fold) ? saved.fold : defaults.fold
    };
  } catch {
    return {...defaults};
  }
}

export function mountPreferences(form) {
  const {fontSize, wrap, fold} = form.elements;
  const button = form.querySelector('button[type=submit]');
  const status = form.querySelector('[role=status]'), error = form.querySelector('[role=alert]');
  let saved = readEditorPreferences();
  fontSize.value = saved.fontSize;
  wrap.value = saved.wrap;
  fold.value = saved.fold;

  const editorChanged = () => fontSize.valueAsNumber !== saved.fontSize || wrap.value !== saved.wrap || fold.value !== saved.fold;
  function updateButton() {
    button.disabled = !form.checkValidity() || !editorChanged();
  }
  form.oninput = () => {
    status.textContent = '';
    error.hidden = true;
    updateButton();
  };
  form.onsubmit = event => {
    event.preventDefault();
    try {
      if (editorChanged()) {
        const next = {fontSize:fontSize.valueAsNumber, wrap:wrap.value, fold:fold.value};
        localStorage.setItem(storageKey, JSON.stringify(next));
        saved = next;
      }
      status.textContent = t('Saved');
    } catch {
      error.textContent = t('The browser could not save these settings.');
      error.hidden = false;
    }
    updateButton();
  };
  updateButton();
}
