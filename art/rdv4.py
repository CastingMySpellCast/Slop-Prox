"""Render the RDV4 with Blue Shark using Blender 4.3 in background mode.

Run blender -b -P art/rdv4.py. The PNG is checked in, so the Android build
does not require Blender. Set OUT for a different output path, and FONT_DIR
to the root folder for DejaVu and URW Base 35 fonts.
"""

import math as m
import os
import random
from pathlib import Path
import bpy as b
from mathutils import Vector
b.ops.wm.read_factory_settings(use_empty=True)
s = b.context.scene
s.render.engine = 'CYCLES'
s.cycles.samples = int(os.getenv('SAMPLES', '38'))
s.cycles.use_denoising = False
s.cycles.max_bounces = 3
s.cycles.sample_clamp_indirect = 1.1
s.cycles.transparent_max_bounces = 6
s.render.film_transparent = True
s.render.resolution_x = int(os.getenv('WIDTH', 1200))
s.render.resolution_y = int(s.render.resolution_x * 0.55)
s.render.resolution_percentage = 100
s.render.filepath = os.getenv('OUT', str(Path(__file__).resolve().parents[1] / 'app/src/main/res/drawable-nodpi/rdv4.png'))
s.render.image_settings.file_format = 'PNG'
s.render.image_settings.color_mode = 'RGBA'
s.world = b.data.worlds.new('Studio')
s.world.use_nodes = True
s.world.node_tree.nodes['Background'].inputs[0].default_value = (0.58, 0.65, 0.78, 1)
s.world.node_tree.nodes['Background'].inputs[1].default_value = 0.67
s.view_settings.view_transform = 'AgX'
s.view_settings.exposure = -0.28
s.view_settings.look = 'AgX - Medium High Contrast'

def mat(name, col, met=0.0, rough=0.4):
    a = b.data.materials.new(name)
    a.use_nodes = True
    node = a.node_tree.nodes['Principled BSDF']
    node.inputs['Base Color'].default_value = (*[pow(x / 255, 2.2) for x in bytes.fromhex(col)], 1)
    node.inputs['Metallic'].default_value = met
    node.inputs['Roughness'].default_value = rough
    return a

brass = mat('Gold', 'E5AC55', 0.66, 0.25)
gold = mat('Gold foil', 'F4BC63', 0.46, 0.3)
silver = mat('Aluminum', 'CAC4BC', 0.85, 0.22)
steel = mat('Stainless', '776D64', 0.9, 0.33)
black = mat('Black anodized', '17181C', 0.4, 0.4)
pcb = mat('Matte PCB', '1E1F25', 0.26, 0.63)
plate = mat('Plate', '212128', 0.19, 0.65)
dark = mat('Gaps', '06080B', 0.34, 0.55)
case = mat('Case', '17181D', 0.14, 0.46)
blue = mat('Blue FR4', '11244B', 0.14, 0.45)
green = mat('Green FR4', '0C6050', 0.18, 0.37)
white = mat('White silkscreen', 'DCDFE4', 0.1, 0.58)
red = mat('Red cable', 'AE1620', 0, 0.4)
ink = mat('Ink', '0B519A', 0.12, 0.43)
chip = mat('IC', '1E1F24', 0.1, 0.52)
gray = mat('Marking', '8C8F91', 0.2, 0.49)
cream = mat('PA', 'F4DBB6', 0.06, 0.29)
glass = mat('Acrylic', '71829C', 0.45, 0.16)
nodes = glass.node_tree.nodes
links = glass.node_tree.links
mix = nodes.new('ShaderNodeMixShader')
mix.inputs[0].default_value = 0.065
links.new(nodes.new('ShaderNodeBsdfTransparent').outputs[0], mix.inputs[1])
links.new(nodes['Principled BSDF'].outputs[0], mix.inputs[2])
links.new(mix.outputs[0], nodes['Material Output'].inputs[0])

def add(data, ma):
    o = b.data.objects.new(data.name, data)
    s.collection.objects.link(o)
    if ma:
        data.materials.append(ma)
    return o


def loop(x, y, w, h, r, n=7):
    return [(x + sx * (w / 2 - r) + r * m.cos(a), y + sy * (h / 2 - r) + r * m.sin(a)) for i, (sx, sy) in enumerate(((1, 1), (-1, 1), (-1, -1), (1, -1))) for j in range(n + 1) for a in [(i + j / n) * m.pi / 2]]


def prism(pts, z, d, ma, be=0):
    n = len(pts)
    verts = [(x, y, z + t) for t in (0, d) for x, y in pts]
    fa = [tuple(reversed(range(n))), tuple(range(n, 2 * n))]
    fa.extend([(i, (i + 1) % n, (i + 1) % n + n, i + n) for i in range(n)])
    me = b.data.meshes.new(ma.name)
    me.from_pydata(verts, [], fa)
    o = add(me, ma)
    if be:
        q = o.modifiers.new('Fillet', 'BEVEL')
        q.width = be
        q.segments = 3
        q.harden_normals = True
        o.modifiers.new('Normal', 'WEIGHTED_NORMAL')
    return o


def box(x, y, z, w, h, d, ma, r=0, be=0):
    pts = loop(x, y, w, h, r) if r else [(x + i * w / 2, y + j * h / 2) for i, j in ((1, 1), (-1, 1), (-1, -1), (1, -1))]
    return prism(pts, z, d, ma, be)


def disk(x, y, z, r, d, ma, be=0, n=36):
    return prism([(x + r * m.cos(a * m.tau / n), y + r * m.sin(a * m.tau / n)) for a in range(n)], z, d, ma, be)


def line(pts, z, ma, width=0.1, cyclic=False):
    cv = b.data.curves.new('Trace', 'CURVE')
    cv.dimensions = '3D'
    cv.bevel_depth = width
    cv.bevel_resolution = 3
    p = cv.splines.new('POLY')
    p.points.add(len(pts) - 1)
    for point, co in zip(p.points, pts):
        point.co = (*co, 1) if len(co) == 3 else (*co, z, 1)
    p.use_cyclic_u = cyclic
    return add(cv, ma)


def rim(x, y, z, w, h, rad, ma, width=0.1):
    return line(loop(x, y, w, h, rad, 14), z, ma, width, True)

fonts = [b.data.fonts.load(str(Path(os.getenv('FONT_DIR', '/usr/share/fonts')) / f)) for f in ('truetype/dejavu/DejaVuSansMono-Bold.ttf', 'opentype/urw-base35/Z003-MediumItalic.otf')]

def label(x, y, z, txt, size, ma, script=0, angle=-90):
    c = b.data.curves.new('Print', 'FONT')
    c.body = txt
    c.font = fonts[script]
    c.size = size
    c.align_x = 'CENTER'
    c.align_y = 'CENTER'
    c.space_line = 0.84
    if script:
        c.extrude = 0.01
        c.offset = 0
    o = add(c, ma)
    o.location = (x, y, z)
    o.rotation_euler.z = m.radians(angle)
    return o


def screw(x, y, z, r=1.55):
    disk(x, y, z, 0.99 * r, 0.34, steel, 0.08)
    disk(x, y, z + 0.32, r, 0.72, silver, 0.25)
    disk(x, y, z + 1.045, 0.51 * r, 0.014, steel, 0, 6)
    disk(x + 0.05, y + 0.04, z + 1.066, 0.4 * r, 0.005, dark, 0, 6)
    disk(x + 0.05, y + 0.04, z + 1.074, 0.31 * r, 0.006, steel, 0, 6)

# Stacked antenna boards
#: base
box(-17, 0, 0, 66, 55, 1.38, pcb, 5.3, 0.24)
#: hf
box(-17, 0, 1.4, 66, 55, 1.4, pcb, 5.3, 0.21)
rim(-17, 0, 1.42, 65.7, 54.7, 5.1, steel, 0.09)
for off in [0, 1.45]:
    rim(-25.8, 0, 2.815, 46 - off, 53.4 - off, 4.65 - off * 0.5, brass, 0.17)
label(-34, 0, 2.845, 'HF ANT 2.3uH±5%\nDual pocket ANT V6\nCenter Freq:13.56MHz\nPROXGRIND', 2.44, white)
for y in [23.4, 18, 12.6, -12.6, -18, -23.4]:
    disk(11.75, y, 2.8, 2.52, 0.22, brass, 0.08)
    screw(11.75, y, 3.02, 1.9)
    line([(11.8, y), (9.4, y - 2.6), (7, y - 2.6)], 2.81, gold, 0.14)
    label(8.9, y, 2.85, 'C' + str(int(abs(y))), 1.15, gold)
for y, txt in ((25.55, 'HF'), (-25.55, 'LF')):
    box(7.6, y, 2.816, 3.4, 2.5, 0.03, gold)
    label(7.6, y, 2.86, txt, 1.8, black)
#: lf
box(-6.2, 0, 3, 27.2, 50.5, 1.65, dark, 4.1, 0.3)
box(-6.2, 0, 4.65, 27.2, 50.5, 1.1, plate, 4.1, 0.18)
rim(-6.2, 0, 5.76, 26.2, 49.5, 3.65, gold, 0.2)
for x in (-12.8, 0.45):
    for y in [-18.6, 18.6]:
        screw(x, y, 5.75, 1.64)
label(1.15, -3.2, 5.79, 'Proxmark3', 6.7, gold, 1)
label(-6.1, 0, 5.79, 'Iceman Collection', 5.8, gold, 1)
label(-12.7, 0, 5.79, 'ProxGrind', 5.1, gold, 1)
line([(3, 12), (-1, 9.9), (-1, 14.1), (3, 12), (1.1, 10.95), (1.1, 13.15), (3, 12), (4.4, 12)], 5.8, gold, 0.34)
line([(3.5, 10.7), (3.5, 13.3)], 5.8, gold, 0.34)

#: flex
# Flex cable
box(11.8, 0, 2.9, 6.3, 15.3, 1.1, dark, 0.7, 0.15)
box(11.5, 0, 4, 5.7, 13.8, 0.94, cream, 0.22, 0.1)
box(10.2, 0, 4.9, 1, 12.1, 0.6, black, 0.1, 0.06)
box(14.7, 0, 5.05, 8.25, 10.6, 0.32, white, 0.1, 0.08)
label(14, 0, 5.4, 'AWM\n20624', 2.6, ink)

#: enclosure
# Blue Shark enclosure and cooling fins
box(32.6, 0, 0.05, 34.7, 55.55, 2.2, black, 2.55, 0.48)
box(32.6, 0, 2.3, 34.7, 55.55, 9.6, case, 2.16, 0.55)
rim(32.6, 0, 2.24, 34.53, 55.44, 2.32, dark, 0.15)
#: module
box(15.77, 0, 0.9, 2.63, 53.4, 5.35, black, 0.86, 0.45)
box(33.25, -3.3, 11.84, 31.38, 46.22, 0.33, blue, 1.3, 0.07)
for x in [16.23, 49.05]:
    box(x, -3.15, 11.32, 1.81, 47.7, 4.47, case, 0.84, 0.27)
for y in [-26.94, 19.94]:
    box(32.64, y, 11.48, 33.5, 1.8, 4.32, case, 0.75, 0.24)
box(32.6, 23.72, 11.73, 34.7, 8.1, 1.1, black, 1.3, 0.3)
for i in range(13):
    x = 16.4 + i * 2.7
    if abs(x - 26) < 3.4:
        continue
    box(x, 23.67, 12.55, 1.55, 8.07, 3.35, black, 0.7, 0.46)
disk(26, 23.6, 12.8, 3.95, 2.7, case, 0.48)
disk(26, 23.6, 15.49, 2.98, 0.15, dark, 0.05)
disk(26, 23.6, 15.63, 2.28, 0.54, silver, 0.2)

# Bluetooth board, chips, components and antenna
box(38.75, -0.24, 12.19, 16.6, 36.82, 0.81, green, 0.28, 0.1)
random.seed(5)

def smd(x, y, z, w=1.45, h=0.8):
    box(x, y, z, w, h, 0.42, silver, 0, 0.08)
    box(x, y, z + 0.01, w * 0.64, h + 0.05, 0.45, random.choice([chip, chip, cream, steel]), 0, 0.05)

for i in range(19):
    for x in (30.65, 46.78):
        y = 17.32 - i * 1.52
        box(x, y, 12.94, 1.65, 0.84, 0.19, brass, 0.15, 0.04)
        disk(x, y, 13.125, 0.28, 0.14, silver, 0.03, 12)
for y in [9.9, -0.24]:
    for i in range(10):
        for x in (31.95, 42.58):
            box(x, y - 3.8 + i * 0.85, 13.06, 1, 0.4, 0.24, silver)
    box(37.25, y, 13, 10.2, 9.45, 1.25, chip, 0.36, 0.17)
    label(37.3, y, 14.26, 'CSR\nBC417', 2.08, gray)
    disk(33.12, y + 3.93, 14.26, 0.32, 0.015, gray)
for i in range(14):
    smd(44.7, 16.9 - i * 1.4, 13)
for j in range(4):
    for i in range(6):
        smd(32.66 + i * 2.28, -6.25 - j * 1.52, 13)
for i in range(5):
    smd(33 + i * 2.55, 16.4, 13)
    smd(20.6 + i * 1.86, 10, 12.22)
line([(32, -12), (32, -17), (33.8, -17), (33.8, -13), (35.6, -13), (35.6, -17), (37.4, -17), (37.4, -13), (39.2, -13), (39.2, -17), (41, -17), (41, -13), (42.8, -13), (42.8, -17), (44.6, -17), (44.6, -13), (46, -13)], 13.06, gold, 0.42)
box(23.75, 1.2, 12.2, 5.99, 13.64, 1.54, cream, 0.18, 0.12)
box(21.5, 1.2, 13.76, 1.6, 11.2, 0.47, chip, 0.12, 0.06)
for i in range(16):
    box(26.7, 6.65 - i * 0.72, 12.3, 2, 0.34, 0.29, silver)
    box(21.42, 6.65 - i * 0.72, 14.21, 0.82, 0.31, 0.035, silver)
for i in range(8):
    for x in (22.48, 25.48):
        smd(x, -7.68 - i * 1.38, 12.22)
for x in (29, 40.65):
    rim(x, -22.56, 12.22, 9.77, 5.34, 0.26, gold, 0.12)
    label(x, -21.87, 12.25, 'POWER\nSWITCH' if x == 29 else 'BT\nSWITCH', 1.72, gold, 0, 180)
    box(x, -25.07, 12.31, 7.71, 2.62, 1.76, cream, 0.38, 0.23)
    box(x, -27.78, 9.4, 5.15, 0.6, 3.42, dark, 0.26, 0.12)
    box(x - 0.99, -28.3, 9.95, 1.83, 1.27, 2.24, cream, 0.28, 0.13)
for x, ma in ((19.35, red), (18.46, black)):
    line([(x, -26.3, 13), (x, -9.9, 13.28), (x + 0.95, -6.34, 13.1)], 0, ma, 0.45)
label(24.7, 14.52, 12.3, 'BLUE\nSHARK', 2.35, gold, 0, 180)
box(32.61, -3.6, 15.25, 31.6, 46.84, 0.51, glass, 1.06, 0.18)
rim(32.61, -3.6, 15.73, 31.43, 46.42, 0.96, steel, 0.094)

#: studio
# Studio lighting and camera
def aim(o, loc, target):
    o.location = loc
    o.rotation_euler = (Vector(target) - Vector(loc)).to_track_quat('-Z', 'Y').to_euler()


def light(loc, sz, pwr, color):
    data = b.data.lights.new('Softbox', 'AREA')
    o = add(data, None)
    data.shape = 'DISK'
    data.size = sz
    data.energy = pwr
    data.color = color
    aim(o, loc, (0, 0, 4))

light((-62, -48, 125), 92, 160000, (1, 0.86, 0.73))
light((92, -34, 87), 75, 98000, (0.88, 0.93, 1))
light((-16, 64, 50), 66, 71000, (0.76, 0.84, 1))
light((15, -90, 16), 72, 27000, (0.96, 0.98, 1))
cam = b.data.cameras.new('Product')
s.camera = add(cam, None)
aim(s.camera, (-44, -180, 160), (0, 0, 8.4))
cam.type = 'ORTHO'
cam.ortho_scale = 117
if os.getenv('CROP'):
    s.render.use_border = True
    s.render.use_crop_to_border = True
    s.render.border_min_x = 0.34
    s.render.border_max_x = 0.62
    s.render.border_min_y = 0.2
    s.render.border_max_y = 0.73
b.ops.render.render(write_still=True)
