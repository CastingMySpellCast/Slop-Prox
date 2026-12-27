import * as THREE from 'three';
import { mergeGeometries } from 'three/addons/utils/BufferGeometryUtils.js';

export const boards = [
  {name:'Standard · LF + HF', label:'Dual', band:'Dual'},
  {name:'Medium · HF', label:'HF', band:'HF'},
  {name:'Medium · LF', label:'LF', band:'LF'},
  {name:'Long · HF', label:'HF XL', band:'HF', wide:true},
  {name:'Long · LF', label:'LF XL', band:'LF', wide:true}
];

export function thumbnail({band,wide}) {
  const navy = band === 'HF' && !wide;
  const border = navy ? '#3e76a6' : '#51535b';
  const outer = wide ? 38 : 32;
  const inner = wide ? '<rect x="6" y="6" width="26" height="26" rx="1.4" />'
    : band === 'LF' ? '<rect x="11" y="11" width="15" height="16" rx="2" />' : '';
  const hole = wide ? 'M6 6h26v26H6z' : band === 'LF' ? 'M11 11h15v16H11z' : '';
  return `<svg viewBox="-1 -1 40 40" aria-hidden="true">
    <path fill="${navy?'#134e7c':'#292b32'}" fill-rule="evenodd" d="M${19-outer/2+4} 0h${outer-8}q4 0 4 4v30q0 4-4 4h-${outer-8}q-4 0-4-4V4q0-4 4-4z ${hole}"/>
    <g stroke="${border}" stroke-width=".8" fill="none"><rect x="${20-outer/2}" y="1" width="${outer-2}" height="36" rx="3.5"/>${inner}</g>
    ${band==='Dual'?'<rect x="15" y="3" width="15" height="32" rx="3" fill="#3c3f44" stroke="#deb172" stroke-width=".9"/><path d="M19 12h7m-7 4h7m-7 4h7" stroke="#e4c79e" stroke-width=".9"/>':''}
    ${navy?'<path d="M9 15h12M9 18h10M9 21h14" stroke="#c0dfed" stroke-width="1.2"/>':''}
    ${band==='LF'?'<rect x="10" y="2" width="12" height="2" fill="#deb172"/>':''}
    ${[5,9,29,33].map(y=>`<circle r="1.2" fill="#e0b677" cx="${17+outer/2}" cy="${y}"/>`).join('')}
    </svg>`;
}

function rounded(x,y,w,h,r,shape = new THREE.Shape()) {
  shape.moveTo(x+r,y); shape.lineTo(x+w-r,y);
  shape.quadraticCurveTo(x+w,y,x+w,y+r); shape.lineTo(x+w,y+h-r);
  shape.quadraticCurveTo(x+w,y+h,x+w-r,y+h); shape.lineTo(x+r,y+h);
  shape.quadraticCurveTo(x,y+h,x,y+h-r); shape.lineTo(x,y+r);
  shape.quadraticCurveTo(x,y,x+r,y);
  return shape;
}

function print(group, text, x,y,z, width, height) {
  const canvas = document.createElement('canvas');
  canvas.width=512; canvas.height=180;
  const ctx=canvas.getContext('2d');
  ctx.fillStyle='#f0e6cf';
  ctx.font='bold 59px monospace';
  ctx.fillText(text,12,65,490);
  ctx.font='38px monospace';
  ctx.fillText('PROXMARK3',12,119);
  ctx.fillText('RDV4',12,163);
  const map=new THREE.CanvasTexture(canvas);
  map.colorSpace=THREE.SRGBColorSpace;
  const label=new THREE.Mesh(new THREE.PlaneGeometry(width,height),
    new THREE.MeshBasicMaterial({map, transparent:true,depthWrite:false}));
  label.position.set(x,y,z);
  label.rotation.z=-Math.PI/2;
  group.add(label);
}

// Illustrative replacement PCBs. Dimensions use the scale of the artwork.
export function accessory(index) {
  const {wide,band}=boards[index];
  const lf=band==='LF';
  const group=new THREE.Group();
  group.name='accessory';
  const dark=0x1e222b;
  const main=wide ? (lf?0x262630:0x232d41) : lf ? 0x1c1d21:0x0d5489;
  const gold=0xdcb06b, nickel=0xb4b8c0, ceramic=0xeee0be;
  const buckets=new Map();
  const add=(g,material,x=0,y=0,z=0)=>{
    if (g.index) g=g.toNonIndexed();
    g.translate(x,y,z);
    if (!buckets.has(material)) buckets.set(material,[]);
    buckets.get(material).push(g);
  };
  const box=(x,y,z,w,h,d,material)=>add(new THREE.BoxGeometry(w,h,d),material,x,y,z);
  const disc=(x,y,z,r,h,material)=>add(new THREE.CylinderGeometry(r,r,h,20).rotateX(Math.PI/2),material,x,y,z);
  const w=wide?119:64, h=wide?112:54;
  const left=14.3-w, y0=-h/2, z=2.02, depth=1.66, top=z+depth;
  const shape=rounded(left,y0,w,h,wide?6:4.6);
  if (wide) shape.holes.push(rounded(left+10,y0+10,w-26,h-20,2.8,new THREE.Path()));
  else if(lf) shape.holes.push(rounded(-29,-14.2,21.8,28.4,2.2,new THREE.Path()));
  add(new THREE.ExtrudeGeometry(shape,{depth, bevelSize:.18,bevelThickness:.14,bevelSegments:2,curveSegments:6}),main,0,0,z);
  // Narrow perimeter conductors and screw heads.
  for(let j=0;j<(lf?6:2);j++) {
    const pad=1.15+j*.60;
    const outline=rounded(left+pad,y0+pad,w-pad-8.4,h-2*pad,3.1).getPoints(7);
    const path=new THREE.CatmullRomCurve3(outline.slice(0,-1).map(p=>new THREE.Vector3(p.x,p.y,top+.165)),true);
    add(new THREE.TubeGeometry(path,104,.105,4,true),lf?0x66636a:gold);
  }
  for(const y of [-23.4,-18,-12.6,12.6,18,23.4]) {
    disc(11.75,y,top+.18,2.36,.19,gold);
    disc(11.75,y,top+.59,1.67,.96,nickel);
    disc(11.75,y,top+1.08,.77,.04,dark);
  }
  if (wide) {
    for(const x of [left+5.7,8.6])for(const y of [y0+5.7,-y0-5.7]){
      disc(x,y,top+.18,1.53,.1,gold);disc(x,y,top+.25,1.1,.12,dark);
    }
  }
  const side=lf?-1:1;
  for(let i=0;i<6;i++){
    const y=side*(9+i*2.7);
    box(5.25,y,top+.36,2.98,1.38,.56,nickel);
    box(5.25,y,top+.49,1.75,1.42,.54,i%2?ceramic:dark);
  }
  if(lf){
    for(const y of [-5,5]) {
      box(1.45,y,top+.65,3.9,6.2,1.1,nickel);
      box(1.45,y,top+1.23,3.5,5.7,.4,dark);
      box(1.35,y+.85,top+1.84,2.1,2.6,.95,ceramic);
    }
    box(wide?7:-42,wide?37:-5,top+.2,3.24,13,.1,gold);
  }
  print(group,band+(wide?' LONG':' MID'),wide?4.1:lf?-37:-18,wide?-38:0,top+.33,wide?17:19,6.2);
  for(const [color,geometries] of buckets) {
    const material=new THREE.MeshStandardMaterial({color,
      roughness:color===main?.50:.34, metalness:color===gold||color===nickel?.69:.12});
    group.add(new THREE.Mesh(mergeGeometries(geometries),material));
  }
  return group;
}
