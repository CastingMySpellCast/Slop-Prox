import * as T from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { RoomEnvironment } from 'three/addons/environments/RoomEnvironment.js';
import { boards, accessory } from './antennas.js';

async function loadReader(embedded) {
  let bytes;
  if (embedded) {
    bytes = Uint8Array.from(atob(embedded.textContent.trim()), c => c.charCodeAt(0)).buffer;
    embedded.remove();
  } else {
    const reply = await fetch('reader.glb');
    if (!reply.ok) throw new Error('Missing model');
    bytes = await reply.arrayBuffer();
  }
  return (await new GLTFLoader().parseAsync(bytes, '')).scene;
}

function studio(renderer) {
  const scene = new T.Scene();
  // The environment is rendered on the GPU. Restoring WebGL alone leaves it blank.
  function lightRoom() {
    const pmrem = new T.PMREMGenerator(renderer);
    const room = new RoomEnvironment();
    scene.environment = pmrem.fromScene(room, .04).texture;
    room.dispose();
    pmrem.dispose();
  }
  lightRoom();
  renderer.domElement.addEventListener('webglcontextrestored', lightRoom);
  scene.environmentIntensity = .5;
  function light(x, y, z, color, power) {
    const lamp = new T.DirectionalLight(color, power);
    lamp.position.set(x, y, z);
    scene.add(lamp);
  }
  light(-5, 4, 5, 0xfff6ef, 1.65);
  light(6, 4, -3, 0xcfe4ff, 2.75);
  light(5, -3, 2, 0xffead9, .72);
  return scene;
}

// Every component in the exported assembly uses the same origin, with +Z up.
const lift = {base:-20, hf:5, lf:34, cell:7, battery:37, accessory:16, cover:0};
// Small controls share a mesh with their housing. Point the camera at their
// physical positions and keep them centered while the user rotates the model.
const features = {
  usb: {part:'base', at:[37,-28,-3.1], radius:[6,1.7,2.4]},
  switches: {part:'battery', at:[34.7,-26,11.5], radius:[10,6,5]},
  leds: {part:'base', at:[45.9,0,1.4], radius:[5,24,1.5]}
};
export async function makeScene(canvas, embedded) {
  const renderer = new T.WebGLRenderer({canvas, alpha:true, antialias:true, powerPreference:'low-power'});
  renderer.setPixelRatio(Math.min(2.5, devicePixelRatio));
  const scene = studio(renderer);
  const camera = new T.OrthographicCamera(-1, 1, 1, -1, 1, 1000);
  camera.position.z = 300;
  const model = await loadReader(embedded);
  const orbit = new T.Group();
  scene.add(orbit);
  const objects = new Map();
  const bounds = new T.Box3();
  const tempBox = new T.Box3();
  const center = new T.Vector3();
  const focus = new T.Vector3();
  const ray = new T.Raycaster();

  function add(id, part) {
    part.userData.box = new T.Box3().setFromObject(part);
    part.traverse(mesh => {
      if (!mesh.isMesh) return;
      mesh.userData.id = part.name;
      mesh.material = mesh.material.clone();
      if (mesh.material.transparent) mesh.material.depthWrite = false;
    });
    objects.set(id, part);
    orbit.add(part);
  }
  for (const id of ['base','hf','lf','cell','battery','cover']) add(id,model.getObjectByName(id));

  function configure({board, mode, shark, selected}) {
    const show = new Set(['base']);
    if (shark) {
      show.add('battery');
      show.add('cell');
    }
    if (mode === 'closed') show.add('cover');
    if (board === 0) {
      show.add('hf');
      show.add('lf');
    } else {
      if (!objects.has(board)) add(board,accessory(board));
      show.add(board);
    }
    for (const [id,part] of objects) {
      part.visible = show.has(id);
      if (!part.visible) continue;
      part.traverse(mesh => {
        if (mesh.material?.emissive)
          mesh.material.emissive.set(part.name === selected ? 0x8d3b10 : 0x000000);
      });
    }
  }

  let width = 0, height = 0;
  function draw({board, yaw, tilt, zoom, selected}, separation) {
    if (!canvas.clientWidth || !canvas.clientHeight) return;
    if (canvas.clientWidth !== width || canvas.clientHeight !== height) {
      width = canvas.clientWidth;
      height = canvas.clientHeight;
      renderer.setSize(width, height, false);
    }
    orbit.rotation.set(tilt - Math.PI / 2, 0, yaw, 'XYZ');
    for (const part of objects.values()) part.position.z = lift[part.name] * separation;
    orbit.updateMatrixWorld(true);
    // Reframe the visible pieces as the assembly opens or the board changes.
    bounds.makeEmpty();
    for (const part of objects.values()) {
      if (part.visible) bounds.union(tempBox.copy(part.userData.box).applyMatrix4(part.matrixWorld));
    }
    bounds.getCenter(center);
    if (selected && zoom > 1) {
      const feature = features[selected];
      const id = feature?.part || selected;
      const part = objects.get(id === 'accessory' ? board : id);
      if (feature) focus.fromArray(feature.at);
      else part.userData.box.getCenter(focus);
      focus.applyMatrix4(part.matrixWorld);
      center.lerp(focus, Math.min(1, zoom - 1));
    }
    const wide = boards[board].wide;
    // Preserve room for both rows of controls at the default zoom on short screens.
    const padding = Math.min(124, height * .5);
    const scale = zoom * Math.min(
      (width * .90) / Math.max(wide ? 166 : 112, bounds.max.x - bounds.min.x),
      (height - padding) / Math.max(wide ? 125 : 68, bounds.max.y - bounds.min.y)
    );
    camera.left = center.x - width / (2 * scale);
    camera.right = center.x + width / (2 * scale);
    camera.top = center.y + height / (2 * scale);
    camera.bottom = center.y - height / (2 * scale);
    camera.updateProjectionMatrix();
    renderer.render(scene, camera);
  }

  function pick(x, y) {
    const rect = canvas.getBoundingClientRect();
    ray.setFromCamera(new T.Vector2(2*(x-rect.left)/rect.width - 1, 1-2*(y-rect.top)/rect.height), camera);
    const visible = orbit.children.filter(child => child.visible);
    const hit = ray.intersectObjects(visible, true)[0];
    if (!hit) return '';
    const part = hit.object.userData.id;
    const xyz = hit.object.worldToLocal(hit.point).toArray();
    for (const [id,feature] of Object.entries(features)) {
      if (part === feature.part && xyz.every((v,i) => Math.abs(v-feature.at[i]) <= feature.radius[i])
          && !(id === 'leds' && objects.get('battery').visible)) return id;
    }
    return part;
  }
  return {configure,draw,pick};
}
