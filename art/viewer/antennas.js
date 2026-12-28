import * as THREE from 'three';
import { mergeGeometries } from 'three/addons/utils/BufferGeometryUtils.js';

export const boards = [
  {name:'Standard · LF + HF', label:'Dual', band:'Dual'},
  {name:'Medium · HF', label:'HF', band:'HF'},
  {name:'Medium · LF', label:'LF', band:'LF'},
  {name:'Long · HF', label:'HF XL', band:'HF', wide:true},
  {name:'Long · LF', label:'LF XL', band:'LF', wide:true}
];

// Top views with the connector side on the left, as in the default camera.
export function thumbnail({band,wide}) {
  const blue = band === 'HF' && !wide;
  const size = wide ? 38 : 32;
  const x = 19-size/2, y = wide ? 0 : 3;
  const loop = wide ? [x+5,y+3.7,29.6,30.6] : band === 'LF' ? [x+12,y+8,14,16] : null;
  const hole = loop ? `M${loop[0]} ${loop[1]}v${loop[3]}h${loop[2]}v-${loop[3]}z` : '';
  const pads = wide ? [11.3,13.1,14.9,23.1,24.9,26.7] : [6.4,9.2,12,26,28.8,31.6];
  return `<svg viewBox="-1 -1 40 40" aria-hidden="true">
    <path fill="${blue?'#14508f':'#292b32'}" stroke="${blue?'#8f8a80':'#5b5d66'}" stroke-width=".8" fill-rule="evenodd" d="M${x+3} ${y}h${size-6}q3 0 3 3v${size-6}q0 3-3 3h-${size-6}q-3 0-3-3V${y+3}q0-3 3-3z${hole}"/>
    ${band==='Dual'?'<path d="M15 5h17q1.5 0 1.5 1.5v25q0 1.5-1.5 1.5H15" stroke="#deb172" stroke-width="1.1" fill="none"/><rect x="8.5" y="4.6" width="12.5" height="28.8" rx="1.5" fill="#33353c" stroke="#deb172" stroke-width=".9"/><path d="M12 12v14m3-16v18m3-14v10" stroke="#e4c79e" stroke-width=".9"/>':''}
    ${blue?'<circle cx="21" cy="19" r="9.8" stroke="#f1f3f4" stroke-width="2.4" fill="none"/>':''}
    ${wide?[[3,3],[35,3],[3,35],[35,35]].map(([cx,cy])=>`<circle r="1" fill="#e0b677" cx="${cx}" cy="${cy}"/>`).join(''):''}
    ${pads.map(cy=>`<circle r="${wide?.9:1.3}" fill="#e0b677" cx="${x+1.4}" cy="${cy}"/>`).join('')}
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

const PAD_X = 10.7, PADS = [20,15.5,11];   // Same screws as art/reader.py, in millimeters.
const BOARD = {z:3.6, depth:1};

function texture(width, height, paint) {
  const canvas = document.createElement('canvas');
  canvas.width=width; canvas.height=height;
  paint(canvas.getContext('2d'));
  const map=new THREE.CanvasTexture(canvas);
  map.colorSpace=THREE.SRGBColorSpace;
  return new THREE.MeshBasicMaterial({map, transparent:true, depthWrite:false});
}

function plane(group, material, x,y,z, width,height, turn=Math.PI) {
  const mesh=new THREE.Mesh(new THREE.PlaneGeometry(width,height),material);
  mesh.position.set(x,y,z);
  mesh.rotation.z=turn;
  group.add(mesh);
}

function print(group, text, x,y,z, height) {
  const width=text.length*.62*64+16;
  plane(group,texture(width,80,ctx=>{
    ctx.fillStyle='#eceef0';
    ctx.font='bold 64px monospace';
    ctx.fillText(text,8,62,width-16);
  }),x,y,z,height*width/80,height);
}

// Connector edge from -y to +y: scalloped screw ears around the notch.
function connector(shape, x1) {
  const r=2.35, a=Math.asin(2.25/r);
  for (const side of [-1,1]) {
    const ys=side<0 ? [-20,-15.5,-11] : [11,15.5,20];
    if (side>0) { shape.lineTo(6.2,7.95); shape.lineTo(7,8.75); }
    for (const y of ys) shape.absarc(PAD_X-(13.05-x1),y,r,-a,a,false);
    if (side<0) { shape.lineTo(7,-8.75); shape.lineTo(6.2,-7.95); }
  }
}

// Medium boards share the outline of the standard HF board. Long boards were
// sized from a product photo, using the known distance between their screws.
// The LF versions are not pictured there, so their details are illustrative.
export function accessory(index) {
  const {wide,band}=boards[index];
  const lf=band==='LF';
  const group=new THREE.Group();
  group.name='accessory';
  const dark=0x0c0d10, copper=0x9c8b78;
  const main=lf||wide ? 0x17181d : 0x083c80;
  const gold=0xd09c50, nickel=0xc3c5c9, ceramic=0xe6dcc4;
  const buckets=new Map();
  const add=(g,material,x=0,y=0,z=0)=>{
    if (g.index) g=g.toNonIndexed();
    g.translate(x,y,z);
    if (!buckets.has(material)) buckets.set(material,[]);
    buckets.get(material).push(g);
  };
  const box=(x,y,z,w,h,d,material)=>add(new THREE.BoxGeometry(w,h,d),material,x,y,z);
  const disc=(x,y,z,r,h,material)=>add(new THREE.CylinderGeometry(r,r,h,22).rotateX(Math.PI/2),material,x,y,z);
  const {z,depth}=BOARD, top=z+depth;
  const left=wide?-86.1:-42.9, half=wide?49.35:25, corner=wide?6:5.5;
  const shape=new THREE.Shape();
  shape.moveTo(left+corner,-half);
  if (wide) {
    shape.lineTo(12.6-corner,-half);
    shape.quadraticCurveTo(12.6,-half,12.6,corner-half);
    shape.lineTo(12.6,-22);
  } else shape.lineTo(8.2,-half);
  connector(shape,13.05);
  if (wide) {
    shape.lineTo(12.6,22);
    shape.lineTo(12.6,half-corner);
    shape.quadraticCurveTo(12.6,half,12.6-corner,half);
  } else shape.lineTo(8.2,half);
  shape.lineTo(left+corner,half);
  shape.quadraticCurveTo(left,half,left,half-corner);
  shape.lineTo(left,corner-half);
  shape.quadraticCurveTo(left,-half,left+corner,-half);
  const hole = wide ? [-76.6,-40,76.3,80,1.6] : lf ? [-28.6,-13.6,21,27.2,2] : null;
  if (hole) shape.holes.push(rounded(...hole,new THREE.Path()));
  add(new THREE.ExtrudeGeometry(shape,{depth:depth-.16,bevelSize:.08,bevelThickness:.08,bevelSegments:1,curveSegments:7}),main,0,0,z+.08);

  // Printed conductors, as flat strips just above the surface.
  const trace=(x0,x1,y,r,width,material)=>{
    const outer=rounded(x0,-y,x1-x0,2*y,r);
    outer.holes.push(rounded(x0+width,width-y,x1-x0-2*width,2*(y-width),Math.max(.2,r-width),new THREE.Path()));
    add(new THREE.ShapeGeometry(outer,7),material,0,0,top+.02);
  };
  if (lf) for(let j=0;j<6;j++) {
    const pad=.8+j*.62;
    trace(left+pad,5.4-pad,half-pad,Math.max(1.2,corner-pad),.3,0x55525a);
  } else if (!wide) for(let j=0;j<3;j++) trace(left+.5+j*.6,5.6-j*.6,half-.5-j*.6,4.6-j*.6,.42,copper);

  for(const s of [-1,1]) for(const y of PADS) {
    disc(PAD_X,s*y,top+.03,2.15,.06,gold);
    disc(PAD_X,s*y,top+.45,1.45,.8,nickel);
    disc(PAD_X,s*y,top+.86,.72,.03,dark);
  }
  if (wide) {
    for(const x of [left+4.3,8.3]) for(const y of [-45,45]) {
      disc(x,y,top+.02,1.75,.06,gold);
      disc(x,y,top+.05,1,.05,dark);
    }
    box(1.4,0,top+.02,3,2.4,.05,gold);
  }
  if(lf){
    for(let i=0;i<6;i++){
      const y=-9.6-i*2.4;
      box(4.4,y,top+.25,2.6,1.2,.5,nickel);
      box(4.4,y,top+.29,1.5,1.24,.5,i%2?ceramic:dark);
    }
    for(const y of [-4.6,4.6]) {
      box(1,y,top+.5,2.4,5.4,1,ceramic);
      box(2.6,y+.7,top+.4,.9,1.6,.7,dark);
    }
  } else if (!wide) {
    add(new THREE.RingGeometry(15.6,19.4,64),0xf3f5f6,-17.4,0,top+.02);
    for (const [x,y] of [[-9.8,-9.6],[-8.3,-7]]) disc(x,y,top+.02,1,.05,gold);
    // Speckled print around the screws.
    let seed=7;
    const speckle=texture(56,128,ctx=>{
      ctx.fillStyle='#d9e8f5';
      for(let i=0;i<1500;i++) {
        seed=seed*16807%2147483647;
        ctx.fillRect(seed%56,(seed>>8)%128,1.4,1.4);
      }
    });
    for(const s of [-1,1]) plane(group,speckle,7.1,s*16.8,top+.03,2.6,15.6);
  }
  if (wide) print(group,band+'_ANT_2',-36,-44.8,top+.04,2.6);
  else if (lf) print(group,'LF_ANT_3',-35.6,0,top+.04,2.2);
  else print(group,'HF_ANT_3',-17.4,0,top+.04,2.2);
  for(const [color,geometries] of buckets) {
    const metal=color===gold||color===nickel;
    const material=new THREE.MeshStandardMaterial({color, roughness:metal?.32:.5, metalness:metal?.7:.1});
    group.add(new THREE.Mesh(mergeGeometries(geometries),material));
  }
  return group;
}
