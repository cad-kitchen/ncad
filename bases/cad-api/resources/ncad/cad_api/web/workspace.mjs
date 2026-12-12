import {mountDataEditor} from './data-draft.mjs';
import {mountPanes} from './project-panes.mjs';
import {locale, t} from './i18n.mjs';
import {createDrawingViewer} from './drawing-viewer.mjs';
import {createGroupsPanel} from './groups.mjs';
import {decodeMesh} from './mesh-client.mjs';
import {createSceneFocus} from './scene-focus.mjs';
import {createSpecificationsPanel} from './specifications.mjs';
import {createStatisticsPanel} from './statistics.mjs';
import {bindSceneViews} from './scene-views.mjs';
import {createViews} from './views.mjs';
import {createViewCube} from './view-cube.mjs';
import {createViewer} from './viewer.mjs';
import {setStatus} from './loading.mjs';

const byId = id => document.getElementById(id);
const meshKey = build => build && Number.isInteger(build.meshRevision)
  ? `${build.buildId}:${build.historical ? 'history' : 'live'}:${build.meshRevision}` : '';
const timelineAction = {create:t('Create'), update:t('Update'), delete:t('Delete'), edit:t('Edit model')};
const timelineDate = new Intl.DateTimeFormat(locale, {dateStyle:'medium', timeStyle:'short'});

export function mountWorkspace({projectId, endpoint, request, showError}) {
  let project, displayed, loadingMesh, drawingRequest, drawKey;
  let panes;
  let viewer, drawing, views, focus;
  let drawTimer, pendingDraw, paintedScope, draggingRegion = false;
  const data = mountDataEditor({projectId, url:endpoint(projectId) + '/tree?format=pretty', request, showError});
  let geometryCache = new Map(), lastPlacements = new Map();
  let historyRevision = null, timelineLoaded, timelineLoading, scrubTimer;
  let timelineSteps = new Map();
  let picked = null;
  const objectOpacity = new Map();
  let bodyMeshes = new Map();
  const opacityControls = byId('scene-opacity-controls'), opacityInput = byId('scene-opacity');
  const opacityValue = byId('scene-opacity-value'), resetOpacity = byId('reset-scene-opacity');
  const sceneMessage = byId('scene-message');
  const sceneStatus = (message, loading) => setStatus(sceneMessage, message, loading);
  const drawingForm = byId('drawing-form'), drawingStatus = byId('drawing-status');
  const sceneRevision = byId('scene-revision'), timelineMenu = byId('scene-history');
  const timelineTrigger = byId('scene-history-revision'), timelineRange = byId('timeline-range');
  const timelineRevision = byId('timeline-revision'), timelineTime = byId('timeline-time');
  const backToLive = byId('timeline-live');
  const buildEndpoint = id => endpoint(project.projectId) + '/builds/' + id + '/';

  function targetBuild() {
    const build = project?.build;
    return build && historyRevision !== null
      ? {...build, historical:true, meshRevision:historyRevision, sceneRevision:historyRevision}
      : build;
  }

  function showTimeline() {
    const latest = project?.revision ?? 0;
    const available = Boolean(project?.build?.capabilities?.geometry && latest > 0);
    timelineMenu.hidden = !available;
    sceneRevision.hidden = available || displayed?.revision == null;
    backToLive.hidden = !available || historyRevision === null;
    if (!available) {
      timelineMenu.open = false;
      return;
    }
    const revision = historyRevision ?? latest;
    const rangeLabel = t('Revision {current} of {latest}', {current: revision, latest});
    timelineTrigger.textContent = historyRevision === null
      ? t('Revision {revision}', {revision: displayed?.revision ?? latest}) : rangeLabel;
    timelineRange.max = String(latest);
    timelineRange.value = String(revision);
    const step = timelineSteps.get(revision);
    const description = revision === 0 ? t('Initial model')
      : step && [timelineAction[step.action], step.entityType].filter(Boolean).join(' ');
    timelineRevision.value = [rangeLabel, description].filter(Boolean).join(' · ');
    timelineRange.setAttribute('aria-valuetext', timelineRevision.value);
    const time = Date.parse(step?.time);
    timelineTime.textContent = Number.isFinite(time) ? timelineDate.format(time) : '';
    timelineTime.dateTime = Number.isFinite(time) ? step.time : '';
  }

  async function loadTimeline() {
    const revision = project.revision;
    if (!project.build?.capabilities?.geometry || !revision || timelineLoaded === revision || timelineLoading === revision) return;
    timelineLoading = revision;
    try {
      const {steps} = await (await request(endpoint(project.projectId) + '/timeline')).json();
      if (project.revision !== revision) return;
      timelineSteps = new Map(steps.map(step => [step.revision, step]));
      timelineLoaded = revision;
      timelineTime.removeAttribute('title');
      showTimeline();
    } catch (error) {
      // Revision numbers support scrubbing even when descriptive data is unavailable.
      if (project.revision === revision) timelineTime.title = error.message;
    } finally {
      if (timelineLoading === revision) timelineLoading = undefined;
    }
  }

  function chooseRevision(revision) {
    focus?.cancel();
    clearTimeout(scrubTimer);
    scrubTimer = undefined;
    historyRevision = revision < project.revision ? revision : null;
    showTimeline();
    const wanted = targetBuild();
    savedControls();
    if (viewer) {
      if (displayed?.key === meshKey(wanted)) sceneStatus(displayed.empty ? t('The tree has no bodies yet.') : '');
      else sceneStatus(t('Loading revision {revision}…', {revision: historyRevision ?? project.revision}), true);
    }
    refreshOutputs();
    if (historyRevision === null) void loadMeshes(wanted);
    else scrubTimer = setTimeout(() => { scrubTimer = undefined; void loadMeshes(targetBuild()); }, 100);
  }

  timelineRange.oninput = () => chooseRevision(timelineRange.valueAsNumber);
  backToLive.onclick = () => {
    chooseRevision(project.revision);
    timelineMenu.querySelector('summary').focus();
  };

  function showOpacity() {
    opacityControls.hidden = !picked;
    resetOpacity.hidden = !objectOpacity.size;
    if (!picked) return;
    const alpha = viewer.opacityFor(picked.id, picked.instanceId);
    opacityInput.value = String(Math.round((alpha ?? 1) * 100));
    opacityValue.value = opacityInput.value + '%';
    opacityInput.setAttribute('aria-valuetext', opacityValue.value);
  }

  function select(targets) {
    picked = null;
    viewer?.setSelection(targets);
    showOpacity();
  }

  function pick(hit) {
    picked = hit;
    drawing?.clearSelection(false);
    specifications.clearSelection();
    viewer.setSelection(hit ? {[hit.id]: hit.instanceIndex === null ? null : [hit.instanceIndex]} : null);
    showOpacity();
  }

  try {
    const drawCube = createViewCube(byId('view-cube'), angles => {
      focus?.cancel();
      viewer?.orientCamera(angles);
    });
    viewer = createViewer(byId('scene-canvas'), byId('gizmo'), byId('scene-orbit'),
      message => sceneStatus(message), {onPick: pick, onViewChange(yaw, pitch) {
        drawCube(yaw, pitch);
        views?.redraw();
        focus?.redraw();
      }});
  } catch (error) {
    sceneStatus(error.message);
  }
  const camera = byId('scene-camera');
  const cameraOptions = camera.querySelectorAll('input[type="radio"]');
  function syncCameraOptions(state) {
    for (const option of cameraOptions) option.checked = state[option.name] === option.value;
  }
  if (viewer) {
    syncCameraOptions(viewer.cameraState());
    camera.hidden = false;
    camera.addEventListener('change', ({target}) => {
      const {name, value} = target;
      focus?.cancel();
      if (name === 'projection') viewer.setProjection(value);
      if (name === 'orbitMode') viewer.setOrbitMode(value);
      syncCameraOptions(viewer.cameraState());
    });
  }
  try {
    drawing = createDrawingViewer({
      viewport: byId('drawing-preview'), canvas: byId('drawing-canvas'), sheet: byId('drawing-sheet'),
      annotations: byId('drawing-annotations'),
      onSelect: path => select(path ? {[path['mesh-id'] ?? path.id]: Number.isInteger(path['instance-index']) ? [path['instance-index']] : null} : null),
      onError: error => showError('drawing-error', error)
    });
  } catch (error) {
    showError('drawing-error', error.message);
  }
  const specifications = createSpecificationsPanel(select, () =>
    displayed?.key === meshKey(targetBuild()) && displayed?.revision === (historyRevision ?? project.revision));
  const statistics = createStatisticsPanel();
  const groups = createGroupsPanel({
    defaultMaterial: () => project?.settings?.settings.scene,
    load: async (revision, selector) =>
      (await request(endpoint(project.projectId) + '/groups', {revision, selector, buildId: project.build.buildId})).json(),
    applyColors: colors => viewer?.setGroupColors(colors),
    applyOpacity(alpha) {
      viewer?.setGroupOpacity(alpha);
      if (picked && viewer.opacityFor(picked.id, picked.instanceId) === 0) pick(null);
      else showOpacity();
    },
    apply(hidden) {
      viewer?.setHidden(hidden);
      if (picked && hidden.get(picked.id)?.has(picked.instanceIndex ?? 0)) pick(null);
    }
  });

  views = createViews({
    viewer, groups, showModel: () => panes.showModel(),
    beforeSelect: () => focus?.cancel(),
    read:async () => (await request(endpoint(project.projectId) + '/views')).json(),
    write:async command => (await request(endpoint(project.projectId) + '/views',command)).json(),
    changed(dragging=false) { draggingRegion=dragging===true; refreshOutputs(); }
  });
  if (viewer) focus = createSceneFocus(viewer, {
    beforeSelect: () => views.cancelInteraction(),
    cameraChanged: () => syncCameraOptions(viewer.cameraState()),
    read: async () => (await request(endpoint(project.projectId) + '/focus-boxes')).json(),
    write: async command => (await request(endpoint(project.projectId) + '/focus-boxes',command)).json(),
    clipChanged(box) {
      if (picked?.point && box && picked.point.some((v, k) => v < box.min[k] || v > box.max[k])) pick(null);
    }
  });

  function applyObjectOpacity() {
    const materials = new Map();
    if (objectOpacity.size) {
      for (const [id, body] of bodyMeshes) {
        if (body.instances) {
          const values = new Map();
          body.instanceIds.forEach(key => { if (objectOpacity.has(key)) values.set(key, objectOpacity.get(key)); });
          if (values.size) materials.set(id, {instanceOpacity:values});
        } else if (objectOpacity.has(body.entityId)) materials.set(id, {opacity:objectOpacity.get(body.entityId)});
      }
    }
    viewer?.setMaterials(materials);
    showOpacity();
  }

  const savedControls = bindSceneViews({
    request, url:() => endpoint(project.projectId) + '/scene-views',
    ready:() => Boolean(viewer && displayed && displayed.key === meshKey(targetBuild())),
    snapshot() {
      const box = focus?.snapshot();
      return {camera:viewer.cameraState(), groups:groups.snapshot(), objects:[...objectOpacity], ...(box && {focus:box})};
    },
    async restore(view) {
      pick(null);
      focus?.restore(view.focus);
      viewer.restoreCamera(view.camera);
      syncCameraOptions(view.camera);
      objectOpacity.clear();
      for (const [id, alpha] of view.objects) objectOpacity.set(id, alpha);
      applyObjectOpacity();
      await groups.restore(view.groups);
    }
  });

  // Dismiss a tool palette without moving the canvas or taking keyboard focus from it.
  for (const panel of document.querySelectorAll('details[name]')) {
    document.addEventListener('pointerdown', event => { if (panel.open && !panel.contains(event.target)) panel.open = false; });
    panel.addEventListener('keydown', event => {
      if (event.key === 'Escape' && panel.open) { panel.open = false; panel.querySelector('summary').focus(); }
    });
  }

  opacityInput.oninput = () => {
    if (!picked) return;
    const id = picked.instanceIndex === null ? bodyMeshes.get(picked.id)?.entityId : picked.instanceId;
    if (id == null) return;
    objectOpacity.set(id, opacityInput.valueAsNumber / 100);
    applyObjectOpacity();
  };
  resetOpacity.onclick = () => {
    objectOpacity.clear();
    applyObjectOpacity();
  };

  async function loadMeshes(build) {
    const key = meshKey(build);
    if (!key || key === displayed?.key || loadingMesh || scrubTimer) return;
    loadingMesh = key;
    if (viewer) sceneStatus(t('Loading revision {revision}…', {revision: build.meshRevision}), true);
    const root = buildEndpoint(build.buildId);
    const url = root + (build.historical ? 'history/' + build.meshRevision : 'scene');
    const loaded = new Map();
    try {
      const manifest = await (await request(url)).json();
      if (manifest.revision !== build.meshRevision || key !== meshKey(targetBuild())) return;
      const meshes = await Promise.all(manifest.bodies.map(async body => {
        let packet = geometryCache.get(body.mesh) || loaded.get(body.mesh);
        if (!packet) {
          packet = fetch(root + body.mesh).then(response => {
            if (!response.ok) throw Error(t('Could not load the body mesh.'));
            return response.arrayBuffer();
          }).then(decodeMesh);
        }
        loaded.set(body.mesh, packet);
        const previous = lastPlacements.get(body.id);
        const matrices = JSON.stringify(body.instances);
        const instances = previous?.signature === matrices ? previous?.instances : body.instances;
        return {...await packet, ...body, instances, placementSignature: matrices};
      }));
      if (key !== meshKey(targetBuild())) return;
      const hasGeometry = meshes.some(mesh => mesh.triangleCount > 0);
      const keepCamera = Boolean(displayed && !displayed.empty);
      viewer?.setMeshes(meshes, !keepCamera, keepCamera);
      focus?.scene(hasGeometry);
      bodyMeshes = new Map(meshes.map(mesh => [mesh.id, mesh]));
      applyObjectOpacity();
      if (picked) {
        const mesh = meshes.find(body => body.id === picked.id && body.triangleCount > 0);
        const index = mesh?.instances
          ? (mesh.instanceIds ? mesh.instanceIds.indexOf(picked.instanceId) : picked.instanceIndex)
          : null;
        if (!mesh || (mesh.instances && (!Number.isInteger(index) || index < 0 || index >= mesh.instances.length))) pick(null);
        else if (index !== picked.instanceIndex) pick({...picked, instanceIndex: index});
      }
      groups.setScene(project.projectId, manifest.revision, meshes);
      geometryCache = loaded;
      lastPlacements = new Map(meshes.map(mesh => [mesh.id, {signature: mesh.placementSignature, instances: mesh.instances}]));
      displayed = {key, buildId: build.buildId, revision: manifest.revision, empty: !hasGeometry,
        historical: Boolean(build.historical)};
      savedControls();
      sceneRevision.textContent = t('Revision {revision}', {revision: manifest.revision});
      showTimeline();
      if (viewer) sceneStatus(meshes.length ? '' : t('The tree has no bodies yet.'));
      views.scene(manifest.revision);
      refreshOutputs();
    } catch (error) {
      if (key === meshKey(targetBuild())) sceneStatus(error.message);
    } finally {
      loadingMesh = undefined;
      const wanted = targetBuild();
      if (key !== meshKey(wanted)) void loadMeshes(wanted);
    }
  }

  function drawRequest() {
    const saved=views.current();
    if(saved) return {...saved,method:views.method(),...views.paperSettings(),format:'webgl'};
    const [[minX,minY,minZ],[maxX,maxY,maxZ]] = viewer?.bounds() ?? [[0,0,0],[6000,4000,320]];
    const xSize = Math.max(1, maxX-minX), ySize = Math.max(1, maxY-minY), zSize = Math.max(1, maxZ-minZ);
    const margin = Math.max(5, .06*Math.max(xSize,ySize));
    const {view, offset} = drawingForm.elements;
    const plane = view.value;
    const shift = Number.isFinite(offset.valueAsNumber) ? offset.valueAsNumber : 0;
    return {
      name: view.selectedOptions[0].textContent, method: views.method(),
      mode: plane === 'top' ? 'top' : 'section',
      format: 'webgl', ...views.paperSettings(),
      window: {x:minX-margin+(plane === 'y' ? shift : 0), y:minY-margin+(plane === 'x' ? shift : 0),
        width:xSize+2*margin, height:ySize+2*margin, top:maxZ+margin,
        depth:plane === 'top' ? zSize+2*margin : (plane === 'x' ? ySize : xSize)+2*margin},
      section: plane === 'top' ? undefined : {axis:plane, height:zSize+2*margin}
    };
  }

  function refreshDrawing(ready, frame) {
    if (!drawingForm.elements.view.value || !ready || !panes.visible('drawing') || (frame.empty && !views.current()) || !drawing) {
      clearTimeout(drawTimer); drawTimer=undefined;
      pendingDraw = drawKey = undefined;
      byId('drawing-preview').dataset.waiting = 'true';
      if (!drawingForm.elements.view.value) {
        if (ready) setStatus(drawingStatus, t('Create a view or section to see a drawing.'));
        showError('drawing-error');
      }
      return;
    }
    const query = drawRequest(), region = drawingForm.elements.view.value;
    const scope = JSON.stringify([frame.key, region, query.filters]), key = scope + JSON.stringify(query);
    if (key === drawKey) return;
    drawKey = key;
    if (scope !== paintedScope) byId('drawing-preview').dataset.waiting = 'true';
    pendingDraw = {query,...frame,requestKey:key,preview:draggingRegion,region,scope};
    if (!drawTimer && !drawingRequest) drawTimer=setTimeout(()=>{drawTimer=undefined;void pumpDrawing();},90);
    setStatus(drawingStatus, t('Generating drawing…'), true);
    showError('drawing-error');
  }

  async function pumpDrawing() {
    if(drawingRequest || !pendingDraw || drawTimer) return;
    const {query,requestKey,revision,buildId,historical,region,preview,key,scope}=pendingDraw;
    pendingDraw=undefined;drawingRequest=true;
    try {
      const result=await (await request(endpoint(project.projectId)+'/drawing',
        {buildId,revision,historical,request:query})).json();
      const intermediate=preview && draggingRegion && pendingDraw?.key===key && pendingDraw.region===region;
      if((requestKey!==drawKey && !intermediate) || result.buildId!==buildId || result.revision!==revision) return;
      drawing.setDrawing(result.drawing,region);
      paintedScope=scope;
      delete byId('drawing-preview').dataset.waiting;
      if (requestKey === drawKey)
        setStatus(drawingStatus, t('Revision {revision}', {revision}) + (result['path-count'] ? '' : t(' · No matching geometry')));
    } catch(error) {
      if(requestKey===drawKey) {
        setStatus(drawingStatus, '');
        byId('drawing-preview').dataset.waiting='true';
        showError('drawing-error',error.message);
      }
    } finally { drawingRequest=false;void pumpDrawing(); }
  }

  function refreshOutputs() {
    statistics.update(panes.visible('statistics'), project, historyRevision);
    const build = targetBuild();
    const failure = historyRevision === null && project.assemblyError;
    const viewOnly = build?.capabilities?.views.length && !build.capabilities.geometry;
    const frame = viewOnly ? {buildId: build.buildId, revision: project.revision,
      key: build.buildId + ':' + project.revision, historical:false, empty:false} : displayed;
    const ready = !failure && (viewOnly || (frame && frame.key === meshKey(build) && frame.revision === build?.sceneRevision));
    const status = build ? (ready && frame.empty ? t('The tree has no bodies yet.') : t('Waiting for the scene…'))
                         : t('Attach a repository to the project.');
    const waiting = Boolean(build && !ready && !project.assemblyError);
    if (!ready || (frame.empty && !views.current())) setStatus(drawingStatus, failure || status, waiting);
    specifications.update(project, panes.visible('specifications'), historyRevision ?? project.revision);
    if (build?.capabilities && !build.capabilities.views.length) {
      refreshDrawing(false, frame);
      setStatus(drawingStatus, t('This repository has no drawing methods.'));
    } else refreshDrawing(ready, frame);
  }

  for (const control of document.querySelectorAll('[data-camera]')) control.onclick = () => {
    focus?.cancel();
    viewer?.setView(control.dataset.camera, true);
  };
  byId('fit-scene').onclick = () => {
    focus?.cancel();
    viewer?.fit();
  };
  byId('fit-drawing').onclick = () => drawing?.fit();
  panes = mountPanes(byId('project-panes'), projectId, () => {
    if (!panes.visible('model')) focus?.cancel();
    data.update(project.revision, panes.visible('tree'));
    refreshOutputs();
  });
  function setCapabilities(capabilities) {
    views.setCapabilities(capabilities);
    byId('scene-groups').hidden = !capabilities?.groups?.length;
  }
  return {
    hasUnsavedChanges: data.unsaved,
    update(next) {
      const previousSettings = project?.settings?.version;
      const changed = !project || next.build?.buildId !== project.build?.buildId ||
        Boolean(next.build?.capabilities) !== Boolean(project.build?.capabilities);
      project = next;
      if (changed) {
        historyRevision = null;
        clearTimeout(scrubTimer);
        scrubTimer = undefined;
        if (!next.build?.capabilities?.geometry && displayed) {
          viewer?.setMeshes([], true, false);
          displayed = null;
          geometryCache.clear();
          bodyMeshes.clear();
          groups.setScene(project.projectId, project.revision, []);
        }
        if (!next.build || next.build.capabilities || next.assemblyError) setCapabilities(next.build?.capabilities);
      }
      if (next.settings && previousSettings !== next.settings.version) {
        const {scene, drawing} = next.settings.settings;
        viewer?.setDefaultMaterial(scene['model-color'], scene.opacity);
        byId('scene-viewport').style.backgroundColor = scene['background-color'];
        if (picked && viewer.opacityFor(picked.id, picked.instanceId) === 0) pick(null);
        else showOpacity();
        views.setDefaults(drawing);
      }
      if (next.build?.capabilities?.views.length) void views.load();
      if (!next.build) sceneStatus(t('Attach a repository to the project.'));
      else if (historyRevision === null && next.assemblyError) sceneStatus(next.assemblyError);
      else if (next.build.capabilities && !next.build.capabilities.geometry) sceneStatus(t('This repository has no 3D builder.'));
      else if (!displayed && viewer) sceneStatus(t('Loading scene…'), true);
      else if (historyRevision === null && viewer && (next.build.meshRevision ?? -1) < next.revision)
        sceneStatus(t('Loading revision {revision}…', {revision: next.revision}), true);
      showTimeline();
      void loadTimeline();
      void loadMeshes(targetBuild());
      data.update(project.revision, panes.visible('tree'));
      refreshOutputs();
    }
  };
}
