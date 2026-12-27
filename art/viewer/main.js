import {boards, thumbnail} from './antennas.js';
import {bindGestures} from './gestures.js';
import {makeScene} from './scene.js';

const $ = id => document.getElementById(id);
const theme = new URLSearchParams(location.search).get('theme');
const dark = theme ? theme === 'dark' : matchMedia('(prefers-color-scheme:dark)').matches;
document.documentElement.classList.toggle('dark',dark);
if ($('embedded')) {
  document.documentElement.classList.add('standalone');
  $('file-header').hidden = false;
}
const reduced = matchMedia('(prefers-reduced-motion:reduce)');
const modes = ['closed', 'open', 'exploded'];
const defaults = {shark:true, board:0, mode:'open', selected:'', yaw:Math.PI+.3, tilt:.77, zoom:1};
const state = {...defaults};
const angle = value => value % (2*Math.PI);
const clampZoom = value => Math.max(.65, Math.min(2.6, value));
const exploded = () => state.mode === 'exploded';
const wide = () => !!boards[state.board].wide;

function restore() {
  const [mode,shark,board,yaw,tilt,zoom,part] = location.hash.slice(1).split(',');
  if (!modes.includes(mode) || !/^[01]$/.test(shark) || !/^[0-4]$/.test(board)
      || ![yaw,tilt,zoom].every(value => value && Number.isFinite(Number(value)))) return;
  Object.assign(state,{mode, shark:shark === '1', board:+board,
    yaw:angle(+yaw), tilt:angle(+tilt), zoom:clampZoom(+zoom), selected:part || ''});
}

function save() {
  clearTimeout(saveTimer);
  const {mode,shark,board,yaw,tilt,zoom,selected} = state;
  const hash = [mode,Number(shark),board,yaw.toFixed(4),tilt.toFixed(4),zoom.toFixed(3),selected].join(',');
  if (location.hash !== '#'+hash) {
    try { history.replaceState(null,'','#'+hash); } catch { /* Some file viewers restrict history. */ }
  }
}

let saveTimer;
function saveAfterGesture() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(save,120);
}

function parts() {
  const items = [
    ['base','Reader','The bottom shell holds the main board with its processor, the antenna mounts, the USB port and the lanyard loop.']
  ];
  if (!state.board) {
    items.push(['hf','HF board','The larger 13.56 MHz antenna runs around the edge of this board, under the smaller LF board.'],
      ['lf','LF board','The raised low-frequency antenna sits on top of the HF board. It supports 125 and 134 kHz.']);
  } else {
    const board = boards[state.board];
    items.push(['accessory',board.name,(board.band === 'LF' ?
      'Low-frequency board with tuning switches.' : 'High-frequency board for 13.56 MHz.') +
      (wide() ? ' Its larger loop extends beyond the case, so the lid stays off.' : ' The medium board fits under the lid.')]);
  }
  if (state.shark) {
    items.push(['battery','Blue Shark','This add-on replaces the control cover and supplies battery power and a Bluetooth Classic connection. The fins shed heat and the gold zigzag is the radio antenna.'],
      ['cell','Battery cell','A rechargeable 3.7 V lithium-polymer cell fits inside the Blue Shark housing.'],
      ['switches','Switches','Two sliders under the edge of the glass turn the battery and Bluetooth on and off separately.']);
  } else {
    items.push(['panel','Control cover','This cover sits over the button and lights. It comes off to fit the Blue Shark.'],
      ['leds','LEDs','Four mode lights, marked A to D, and four power lights sit along the lanyard end.']);
  }
  items.push(['usb','USB','The USB port is on the long edge of the case, on the opposite side from the Blue Shark switches.']);
  if (!wide()) items.push(['cover','Lid','The removable lid protects the antenna stack. Choose Open to see the boards underneath.']);
  return items;
}

async function init() {
  restore();
  const canvas = $('model');
  const scene = await makeScene(canvas, $('embedded'));
  let spinning = false;
  let separation = exploded() ? 1 : 0;
  let last = 0, frame = 0;
  function requestDraw() {
    if (!frame) frame = requestAnimationFrame(draw);
  }
  function draw(now) {
    frame = 0;
    const dt = Math.min(.08, (now - last) / 1000);
    last = now;
    if (spinning) state.yaw = angle(state.yaw + .75 * dt);
    const target = exploded() ? 1 : 0;
    separation += (target - separation) * (1 - Math.exp(-11 * dt));
    if (reduced.matches || Math.abs(target - separation) < .002) separation = target;
    scene.draw(state, separation);
    if (spinning || separation !== target) requestDraw();
  }
  function spin(enabled) {
    spinning = enabled;
    $('spin').setAttribute('aria-pressed',String(spinning));
    $('spin').querySelector('use').setAttribute('href',spinning ? '#pause' : '#rotate');
    $('spin').querySelector('span').textContent = spinning ? 'Pause' : 'Spin';
    if (enabled) requestDraw();
    else save();
  }
  function cameraHome() {
    state.yaw = exploded() ? Math.PI + .34 : defaults.yaw;
    state.tilt = exploded() ? .31 : defaults.tilt;
    state.zoom = 1;
  }
  function updateCamera(afterGesture = false) {
    $('smaller').disabled = state.zoom <= .65;
    $('bigger').disabled = state.zoom >= 2.6;
    requestDraw();
    if (afterGesture) saveAfterGesture();
    else save();
  }
  function magnify(by) {
    state.zoom = clampZoom(state.zoom * by);
    updateCamera(true);
  }
  function select(id, reveal) {
    const special = ['switches','usb','leds'];
    if (special.includes(state.selected)) cameraHome();
    state.selected = state.selected === id ? '' : id;
    if (state.selected && (reveal || special.includes(id))) {
      if (id === 'cover') state.mode = 'closed';
      else if (id === 'cell' || id === 'hf' || id === 'base') state.mode = 'exploded';
      else if (state.mode === 'closed' && (id === 'lf' || id === 'accessory')) state.mode = 'open';
      cameraHome();
      if ((id === 'battery' || id === 'panel') && !exploded()) state.tilt = 1.15;
      if (special.includes(id)) {
        state.mode = 'open';
        // Switches are on the far side of the default view.
        state.yaw = id === 'switches' ? .035 : Math.PI - .035;
        state.tilt = id === 'usb' ? .12 : id === 'switches' ? .62 : 1.22;
        state.zoom = id === 'leds' ? 1.8 : 2.4;
      }
      if (matchMedia('(max-width:799px)').matches) $('stage').scrollIntoView({block:'nearest'});
    }
    spin(false);
    refresh();
  }
  function refresh() {
    if (wide() && state.mode === 'closed') state.mode = 'open';
    const list = parts();
    const item = list.find(([id])=>id === state.selected);
    if (!item) state.selected = '';
    $('selection').hidden = !item;
    $('hint').hidden = !!item;
    $('component-name').textContent = item?.[1] || '';
    $('summary').textContent = item?.[2] || '';
    $('summary').hidden = !item;
    $('detail').textContent = item?.[2] || (wide() ?
      'The long antenna extends past the case, so the lid stays off. Tap a part to inspect it.' :
      'Tap a part on the model or choose one here to see how it fits. Changes affect only this 3D view.');
    $('shark').setAttribute('aria-checked', String(state.shark));
    $('antenna-name').textContent = boards[state.board].name;
    for (const button of $('modes').children) {
      button.disabled = wide() && button.dataset.mode === 'closed';
      button.setAttribute('aria-pressed', String(button.dataset.mode === state.mode));
    }
    Array.from($('choices').children).forEach((button,i)=>
      button.setAttribute('aria-pressed',String(i === state.board)));
    if ($('parts').dataset.config !== state.board+'-'+state.shark) {
      $('parts').replaceChildren();
      $('parts').dataset.config = state.board+'-'+state.shark;
      for (const [id,label] of list) {
        const button = document.createElement('button');
        button.textContent = label;
        button.dataset.id = id;
        button.onclick = () => select(id,true);
        $('parts').append(button);
      }
    }
    for (const button of $('parts').children)
      button.setAttribute('aria-pressed',String(button.dataset.id === state.selected));
    scene.configure(state);
    updateCamera();
  }

  boards.forEach((board,i)=>{
    const button = document.createElement('button');
    button.innerHTML = thumbnail(board) + board.label;
    button.setAttribute('aria-label',board.name);
    button.onclick = () => {
      state.board = i;
      if (state.mode === 'closed') state.mode = 'open';
      state.selected = '';
      cameraHome();
      refresh();
    };
    $('choices').append(button);
  });
  for (const button of $('modes').children) {
    button.onclick = () => {
      state.mode = button.dataset.mode;
      state.selected = '';
      cameraHome();
      refresh();
    };
  }
  function reset() {
    spin(false);
    cameraHome();
    state.selected = '';
    refresh();
  }
  $('defaults').onclick = () => { Object.assign(state,defaults); reset(); };
  $('resetView').onclick = reset;
  $('shark').onclick = () => {
    state.shark = !state.shark;
    if (state.selected) cameraHome();
    state.selected = '';
    refresh();
  };
  $('deselect').onclick = () => select('',false);
  $('spin').onclick = () => spin(!spinning);
  $('bigger').onclick = () => magnify(1.2);
  $('smaller').onclick = () => magnify(1/1.2);
  bindGestures(canvas, {
    magnify, reset, stop:() => spin(false),
    pick:(x,y) => select(scene.pick(x,y),false),
    rotate(dx,dy) {
      if (spinning) spin(false);
      state.yaw = angle(state.yaw + dx);
      state.tilt = angle(state.tilt + dy);
      requestDraw();
      saveAfterGesture();
    }
  });
  new ResizeObserver(requestDraw).observe(canvas);
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) save();
    else requestDraw();
  });
  canvas.addEventListener('webglcontextlost', e => {
    e.preventDefault();
    $('loading').textContent = 'Restoring 3D view…';
    $('loading').hidden = false;
  });
  canvas.addEventListener('webglcontextrestored', () => location.reload());
  refresh();
  cancelAnimationFrame(frame);
  draw(performance.now());
  $('loading').hidden = true;
  document.body.dataset.ready = '1';
}

init().catch(error => {
  console.error(error);
  $('loading').textContent = '3D needs WebGL 2. Update Android System WebView or try a recent browser, then reopen the viewer.';
  for (const button of document.querySelectorAll('button')) button.disabled = true;
  document.body.dataset.ready = 'error';
});
