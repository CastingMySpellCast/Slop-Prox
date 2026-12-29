// Capture individual contacts so a pinch never ends as a tap on the model.
export function bindGestures(canvas, {rotate, magnify, reset, pick, stop}) {
  const contacts = new Map();
  let moved = false;
  const distance = () => {
    const [a,b] = contacts.values();
    return Math.max(1, Math.hypot(a.clientX-b.clientX, a.clientY-b.clientY));
  };
  canvas.addEventListener('pointerdown', event => {
    if (event.button !== 0) return;
    canvas.setPointerCapture(event.pointerId);
    contacts.set(event.pointerId, event);
    moved = contacts.size > 1;
    stop();
  });
  canvas.addEventListener('pointermove', event => {
    const last = contacts.get(event.pointerId);
    if (!last) return;
    if (contacts.size === 1) {
      const dx = event.clientX-last.clientX, dy = event.clientY-last.clientY;
      if (!moved) {
        // A fingertip wobbles by several pixels during a tap. Turning starts from where
        // that is left behind, so the model does not jump.
        if (Math.hypot(dx,dy) < 9) return;
        moved = true;
      } else rotate(dx * .012, dy * .012);
    } else if (contacts.size === 2) {
      const old = distance();
      contacts.set(event.pointerId,event);
      magnify(distance() / old);
    }
    contacts.set(event.pointerId,event);
  });
  canvas.addEventListener('pointerup', event => {
    if (contacts.delete(event.pointerId) && !moved) pick(event.clientX,event.clientY);
  });
  for (const name of ['pointercancel','lostpointercapture'])
    canvas.addEventListener(name, event => contacts.delete(event.pointerId));
  canvas.addEventListener('wheel', event => {
    event.preventDefault();
    magnify(Math.exp(-event.deltaY * .0016));
  }, {passive:false});
  canvas.addEventListener('keydown', event => {
    // Ctrl+plus, Alt+Left and the like belong to the browser.
    if (event.ctrlKey || event.altKey || event.metaKey) return;
    switch (event.key) {
      case 'ArrowLeft': rotate(-.18,0); break;
      case 'ArrowRight': rotate(.18,0); break;
      case 'ArrowUp': rotate(0,-.18); break;
      case 'ArrowDown': rotate(0,.18); break;
      case '+': case '=': magnify(1.2); break;
      case '-': magnify(1/1.2); break;
      case 'Home': reset(); break;
      default: return;
    }
    event.preventDefault();
  });
}
