import {build} from 'esbuild';
import {readFileSync, writeFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

const assets = fileURLToPath(new URL('../../app/src/main/assets/viewer/', import.meta.url));
const license = readFileSync('../../notices/three-LICENSE.txt','utf8');
await build({
  entryPoints:['main.js'],
  format:'iife',
  // old enough for a phone whose WebView is not updated
  target:'chrome69',
  minify:true,
  bundle:true,
  // the bundle is the app's own code (GPL) with three.js (MIT) inside
  banner:{js:'/*!\nProxmark Pocket 3D viewer\nSPDX-License-Identifier: GPL-3.0-or-later\n\nIncludes three.js:\n\n'+license+'*/'},
  outfile:assets+'viewer.js',
});

// A single offline file for people who want to try the model without Android.
if (process.argv[2]) {
  const file = name => readFileSync(assets+name,'utf8');
  const model = readFileSync(assets+'reader.glb','base64');
  const js = file('viewer.js').replace(/<\/script/gi,'<\\/script');
  const html = file('index.html')
    .replace('<link rel="stylesheet" href="viewer.css">',()=>'<style>'+file('viewer.css')+'</style>')
    .replace('<script src="viewer.js"></script>',()=>
      '<script id="embedded" type="application/octet-stream">'+model+'</script><script>'+js+'</script>');
  writeFileSync(process.argv[2],html);
}
