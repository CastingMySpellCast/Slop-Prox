"""Build the mobile, Z-up product viewer model with Blender 4.3.

    blender --background --factory-startup --python-exit-code 1 -P art/viewer_model.py

Coordinates are approximate, for illustration. This file reuses the artwork
from rdv4.py without rendering its still or touching the original PNG.
"""
from pathlib import Path
from math import pi
import re
import bpy as b

source_path = Path(__file__).with_name("rdv4.py")
output = source_path.resolve().parents[1] / "app/src/main/assets/viewer/reader.glb"
output.parent.mkdir(parents=True, exist_ok=True)
source = source_path.read_text(encoding="utf8")
# rdv4.py marks where each part starts with a "#: name" line. A missing or
# unknown marker stops the build here instead of putting geometry in the wrong part.
pieces = re.split(r"^#: (\S+)\n", source, flags=re.M)
assert pieces[1::2] == ["base", "hf", "lf", "flex", "enclosure", "module", "studio"], pieces[1::2]
section = dict(zip(pieces[1::2], pieces[2::2]))
setup, base_code, board_code, plate_code = pieces[0], section["base"], section["hf"], section["lf"]
# the still's solid enclosure and its studio lighting are left out
flex, module = section["flex"], section["module"]
exec(compile(setup, str(source_path), "exec"))

# Preserve the profile of the still at lower tessellation. Remove bevels from
# tiny chip contacts and flatten printed text onto the surface.
original_prism, original_loop, original_disk = prism, loop, disk

def loop(x, y, w, h, r, n=7):
    return original_loop(x, y, w, h, r, 3 if r < 1 else 6)

def disk(x, y, z, r, d, ma, be=0, n=36):
    return original_disk(x, y, z, r, d, ma, be, min(n, 10 if r < 0.8 else 22))

def prism(pts, z, d, ma, be=0):
    if be < 0.1 or d < 0.25:
        be = 0
    obj = original_prism(pts, z, d, ma, be)
    if be:
        obj.modifiers["Fillet"].segments = 2 if be >= 0.18 else 1
    return obj

# Separate by assembly, retaining world-space origins so all six pieces stack
# with identity transforms and can be animated with a single Z translation.
parts = {}
def finish(name):
    parts[name] = [o for o in s.objects if not o.get("part")]
    for obj in parts[name]:
        obj["part"] = name
        if obj.type == "FONT":
            obj.data.resolution_u = 4
            obj.data.extrude = 0
        if obj.type == "CURVE":
            obj.data.bevel_resolution = 1

shell = mat("Graphite", "24252B", .09, .58)
foil = mat("LiPo foil", "C4C9D0", .69, .32)
tape = mat("Insulation", "E19224", .22, .32)
led = mat("Indicator", "E0E4E7", .2, .2)

# Lower case, perimeter seam and the recessed USB connector.
box(0, 0, -6, 100.7, 56.3, 5.36, shell, 5.3, .85)
box(0, 0, -.7, 100.54, 56.15, .66, case, 5.27, .2)
rim(0, 0, -.76, 100.42, 56.1, 5.25, dark, .095)
box(0, 0, -.1, 98.7, 54.6, .14, dark, 4.85)
exec(base_code)
for x in (-43.75, 43.75):
    for y in (-21.6,21.6):
        disk(x,y,-6.12,2.35,.14,dark)
        disk(x,y,-6.19,1.65,.2,black)
        disk(x,y,-6.22,.8,.1,steel,0,6)
        disk(x,y,-6.25,.55,.1,dark,0,6)
# Side-facing receptacle on the long edge, black tongue and five contacts.
def side(x, y, z, w, height, depth, ma, r=.2, bevel=.05):
    obj = box(0,0,0,w,height,depth,ma,r,bevel)
    obj.rotation_euler.x = pi/2
    obj.location = (x,y,z)
    return obj
side(37, -28, -3.14, 11, 4.2, .35, dark, .9)
side(37, -28.31, -3.14, 8.8, 3.27, .18, silver, .65)
side(37, -28.43, -3.14, 8.38, 2.81, .17, dark, .58)
side(37, -28.55, -3.39, 5.91, .87, .12, pcb)
for j in range(5):
    side(35.5 + j * .75, -28.66, -3.2, .34, .31, .04, brass, .05)
for y in (-12, 12):
    box(50.29, y,-3.26,.4,9,1.87,dark,.18)
    box(50.58,y,-3.1,.5,6,1.43,black,.22)
    for offset in (-1.8,-.9,0,.9,1.8):
        box(51,y+offset,-2.99,.25,.35,1.15,case,.1)
# Antenna mounts, threaded inserts, registration marks.
for x in (-12.8, .45, -42):
    for y in (-18.6,18.6):
        disk(x,y,1.38,2,.23,steel)
        disk(x,y,1.6,1.36,.24,brass)
        disk(x,y,1.83,.74,.02,dark)
for y in (23.4,18,12.6,-12.6,-18,-23.4):
    disk(11.75,y,1.38,2.18,.34,brass)
    disk(11.75,y,1.7,1.12,.08,dark)
for i in range(4):
    y = 17-i*2.8
    line([(-39,y),(-31,y),(-24,y-7),(-8,y-7)],1.39,steel,.07)
    disk(-8,y-7,1.39,.57,.08,brass)
label(-29,-6,1.42,"PROXMARK3   RDV4",2.1,gray,0,0)
# Control panel visible when the Blue Shark is lifted off the reader.
box(32.45,0,0,34.82,54.8,1.12,case,3.6,.31)
for i,y in enumerate((21,17,13,9,-9,-13,-17,-21)):
    disk(45.9,y,1.1,1.36,.14,dark)
    disk(45.9,y,1.23,.99,.2,gray if i<4 else led)
    label(42.43,y,1.15,("A","B","C","D","1","2","3","4")[i],2,white,0,90)
for y,ma in [(-18, black),(18,cream)]:
    disk(28.6,y,1.12,2.3,.28,dark)
    disk(28.6,y,1.4,1.91,.86,ma,.27)
box(20.6,0,1.11,4.2,13.6,.46,dark,.57,.16)
for i in range(10):
    box(20.6,i*1.15-5.2,1.57,2.63,.58,.08,gold)
finish("base")

exec(board_code)
finish("hf")
exec(plate_code)
finish("lf")

# Exposed foil pouch with a crimped edge, insulated end, and leads. The
# module skirt obscures it until the housing is lifted in exploded view.
box(33.1,0,2.42,29.43,49.4,6.36,foil,2.5,.92)
box(33.1,0,5.42,30.42,50.5,.36,silver,1.7,.14)
box(33.1,-22.8,2.36,29.58,4.04,6.53,tape,.85,.37)
box(33.1,22.41,2.36,29.53,4.78,6.55,tape,.84,.4)
for x,ma in ((22.4,red),(21,black)):
    line([(x,-23.9,5.6),(x,-25.75,6.1),(x-1.9,-25.9,8.1),(x-2.95,-22.95,9.3)],0,ma,.48)
label(33.1,0,8.81,"Li-Po   3.7 V\n+             −",3.6,gray)
finish("cell")

# Replace the opaque solid enclosure of the still with a hollow sleeve.
exec(flex)
box(32.6,0,9.56,34.7,55.55,2.29,black,2.12,.39)
for x in (16.08,49.11):
    box(x,0,.15,1.66,53.4,9.94,case,.75,.25)
for y in (-26.92,26.92):
    box(32.6,y,.15,33.28,1.71,9.98,case,.79,.27)
rim(32.6,0,2.24,34.53,55.44,2.32,dark,.15)
exec(module)
# Standard glTF alpha blending instead of the path-traced acrylic mix shader.
glass.node_tree.links.new(nodes["Principled BSDF"].outputs[0], nodes["Material Output"].inputs[0])
nodes["Principled BSDF"].inputs["Alpha"].default_value = .17
glass.surface_render_method = "BLENDED"
glass.use_backface_culling = True
finish("battery")

# Snap-on antenna lid.
box(-17.91,0,7.11,65.7,56.71,1.46,shell,5.46,.66)
for y in [-27.93,27.93]:
    box(-17.45,y,-.12,57.2,.82,7.72,shell,.36,.2)
box(-50.38,0,-.08,.82,46.3,7.65,shell,.36,.18)
box(14.38,0,5.54,1.05,47.1,2.3,case,.48,.27)
for x in (-45.33,9.52):
    for y in (-22.95,22.95):
        pts = [(x + r*m.cos(j*pi/18)*(1 if x>0 else -1), y+r*m.sin(j*pi/18)*(1 if y>0 else -1))
               for r,steps in ((5.38,range(10)),(4.6,reversed(range(10)))) for j in steps]
        if x*y<0: pts.reverse()
        prism(pts,-.12,7.66,shell,.15)
finish("cover")

# Bake text, splines and edge profiles. glTF writes one primitive per
# material inside each assembly mesh, without a formatter or decoder plugin.
b.ops.object.select_all(action="SELECT")
b.context.view_layer.objects.active = parts["base"][0]
b.ops.object.convert(target='MESH')
b.ops.object.select_all(action='DESELECT')
for group in parts:
    selected = [obj for obj in s.objects if obj.get("part") == group]
    for obj in selected:
        obj.select_set(True)
    b.context.view_layer.objects.active = selected[0]
    b.ops.object.join()
    obj = b.context.active_object
    b.ops.object.transform_apply(location=True,rotation=True,scale=True)
    obj.name = obj.data.name = group
    obj.select_set(False)
assert set(s.objects.keys()) == {"base", "hf", "lf", "cell", "battery", "cover"}
assert all(obj.type == "MESH" and obj.data.polygons for obj in s.objects)
b.ops.export_scene.gltf(filepath=str(output), export_format="GLB", export_yup=False,
                        export_animations=False, export_cameras=False, export_lights=False,
                        export_tangents=False, export_texcoords=False, export_skins=False)
print("GLB:", output, output.stat().st_size)
