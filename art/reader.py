"""Geometry of the Proxmark3 RDV4, its antennas and the Blue Shark module.

Shared by viewer_model.py, which exports the parts for the interactive viewer,
and rdv4.py, which renders the still. Runs inside Blender 4.3 or newer, or with
the bpy package from PyPI (checked with 5.1).

Units are millimeters. X runs along the reader, with the lanyard end at +43.5
and the antenna end at -43.5. +Y is the side with the USB port and the HF
connector. Z is up and the underside sits at zero. Seen in product photos with
the lanyard on the left, this frame is turned by 180 degrees, so print that
reads normally there has an angle of 180 here, or -90 where it reads upward.

Published sizes: reader 54 x 87 x 10, Blue Shark 54.4 x 29.4 x 13.5, antenna
board 50 wide with M1.6 screws 5, 9.5 and 14 from each edge. The remaining
positions were measured from proxmark.com product photos, which agree with those
sizes to about half a millimeter. Parts that no photo shows, such as the
reader's own circuit board and the battery cell, are illustrative.

FONT_DIR is the root folder for DejaVu and URW Base 35. The gold lettering
looks closest to the real board in Great Vibes from Google Fonts. Point
SCRIPT_FONT at that file, or leave it unset to use Z003.
"""
import os
import random
from math import asin, cos, degrees, hypot, pi, radians, sin
from pathlib import Path

import bpy as b

PADS = (20, 15.5, 11)          # Antenna screws, measured from the center line.
PAD_X = 10.7
MODE_LEDS = (17, 13, 9, 5)     # A to D
POWER_LEDS = (-5.8, -9.7, -13.7, -17.8)
BUTTON_X = 25.6
USB_X = 35
PCB_TOP = 2.6                  # Reader circuit board, inside the bottom shell.
HF_TOP = 4.6
LF_TOP = 6.2
MODULE_TOP = 15.8

fine = False                   # Extra tessellation for the still.
mats = {}
fonts = []


def mat(name, color, metal=0.0, rough=0.4):
    m = b.data.materials.new(name)
    if not m.node_tree:
        m.use_nodes = True
    node = m.node_tree.nodes['Principled BSDF']
    node.inputs['Base Color'].default_value = (*[(x / 255) ** 2.2 for x in bytes.fromhex(color)], 1)
    node.inputs['Metallic'].default_value = metal
    node.inputs['Roughness'].default_value = rough
    mats[name] = m
    return m


def materials():
    mats.clear()
    mat('case', '131417', .05, .5)
    mat('metal', '101114', .35, .36)
    mat('board', '15161A', .1, .5)
    mat('pcb', '13211B', .05, .5)
    mat('dark', '07080A', .1, .6)
    mat('chip', '17181B', .1, .42)
    mat('gold', 'D09C50', .7, .34)
    mat('ink', 'CF9F58', .3, .48)
    mat('steel', 'C9C6C2', .9, .24)
    mat('white', 'E9EAE8', 0, .5)
    mat('cream', 'DAD3BC', 0, .4)
    mat('tan', '9A8B66', .1, .5)
    mat('green', '0B5A48', .1, .4)
    mat('gray', '94989C', .1, .45)
    mat('lens', 'B9B8AC', .1, .25)
    mat('lit', '3E8CFF', 0, .3)
    mat('red', 'C4231F', 0, .4)
    mat('blue', '1D62B8', 0, .4)
    mat('foil', 'BFC4CA', .7, .34)
    mat('tape', 'E19A2E', .1, .35)
    mat('edge', '8FA2B2', .1, .3)
    mat('glass', '8494A8', .1, .08)


# ---- Meshes

def add(data, ma):
    ob = b.data.objects.new(data.name, data)
    b.context.scene.collection.objects.link(ob)
    data.materials.append(mats[ma])
    return ob


def bake(ob):
    """Replace an object with its evaluated mesh, applying modifiers and text."""
    mesh = b.data.meshes.new_from_object(ob.evaluated_get(b.context.evaluated_depsgraph_get()))
    if ob.type == 'MESH':
        ob.modifiers.clear()
        ob.data = mesh
        return ob
    new = b.data.objects.new(ob.name, mesh)
    b.context.scene.collection.objects.link(new)
    new.matrix_world = ob.matrix_world
    b.data.objects.remove(ob)
    return new


def bevel(ob, width, segments=2):
    if width:
        mod = ob.modifiers.new('Edge', 'BEVEL')
        mod.width = width
        mod.segments = segments + (2 if fine and width > .2 else 0)
        mod.limit_method = 'ANGLE'
        mod.angle_limit = radians(40)
        bake(ob)
    return ob


def prism(pts, z, d, ma, be=0, top=None):
    """Extrude a counterclockwise outline. `top` gives a different upper outline."""
    n = len(pts)
    verts = [(x, y, z) for x, y in pts] + [(x, y, z + d) for x, y in top or pts]
    faces = [tuple(reversed(range(n))), tuple(range(n, 2 * n))]
    faces += [(i, (i + 1) % n, (i + 1) % n + n, i + n) for i in range(n)]
    mesh = b.data.meshes.new(ma)
    mesh.from_pydata(verts, [], faces)
    return bevel(add(mesh, ma), be)


def cut(ob, *tools):
    for tool in tools:
        mod = ob.modifiers.new('Cut', 'BOOLEAN')
        mod.operation = 'DIFFERENCE'
        mod.solver = 'EXACT'
        mod.object = tool
        bake(ob)
        b.data.objects.remove(tool)
    return ob


def arc(x, y, r, start, end, n=6):
    n = max(2, n * 2 if fine else n)
    return [(x + r * cos(radians(start + (end - start) * i / n)),
             y + r * sin(radians(start + (end - start) * i / n))) for i in range(n + 1)]


def rounded(x0, x1, y0, y1, r, n=6):
    """Rectangle outline. A tuple of radii goes +x+y, -x+y, -x-y, +x-y."""
    out = []
    for i, (q, sx, sy) in enumerate(zip(r if isinstance(r, tuple) else (r,) * 4, (1, -1, -1, 1), (1, 1, -1, -1))):
        x, y = (x1 if sx > 0 else x0), (y1 if sy > 0 else y0)
        out += arc(x - sx * q, y - sy * q, q, i * 90, i * 90 + 90, n if q > .8 else 3) if q else [(x, y)]
    return out


def box(x, y, z, w, h, d, ma, r=0, be=0):
    return prism(rounded(x - w / 2, x + w / 2, y - h / 2, y + h / 2, r, 4), z, d, ma, be)


def disk(x, y, z, r, d, ma, be=0, n=0):
    n = n or (12 if r < 1 else 18 if r < 2 else 26) * (2 if fine else 1)
    return prism([(x + r * cos(i * 2 * pi / n), y + r * sin(i * 2 * pi / n)) for i in range(n)], z, d, ma, be)


def ribbon(pts, z, width, ma, closed=False):
    """A flat trace or printed line."""
    n = len(pts)
    verts = []
    for i, (x, y) in enumerate(pts):
        before = pts[i - 1] if closed or i else pts[i]
        after = pts[(i + 1) % n] if closed or i < n - 1 else pts[i]
        dirs = [((p[0] - q[0]) / d, (p[1] - q[1]) / d) for p, q in (((x, y), before), (after, (x, y)))
                if (d := hypot(p[0] - q[0], p[1] - q[1])) > 1e-6]
        nx, ny = -sum(d[1] for d in dirs), sum(d[0] for d in dirs)
        length = hypot(nx, ny)
        nx, ny = nx / length, ny / length
        miter = width / 2 / max(.4, nx * -dirs[0][1] + ny * dirs[0][0])
        verts += [(x + nx * miter, y + ny * miter, z), (x - nx * miter, y - ny * miter, z)]
    faces = [(2 * i + 1, (2 * i + 3) % (2 * n), (2 * i + 2) % (2 * n), 2 * i) for i in range(n if closed else n - 1)]
    mesh = b.data.meshes.new(ma)
    mesh.from_pydata(verts, [], faces)
    return add(mesh, ma)


def wire(pts, radius, ma):
    curve = b.data.curves.new(ma, 'CURVE')
    curve.dimensions = '3D'
    curve.bevel_depth = radius
    curve.bevel_resolution = 3 if fine else 1
    curve.resolution_u = 5 if fine else 3
    line = curve.splines.new('BEZIER')
    line.bezier_points.add(len(pts) - 1)
    for point, co in zip(line.bezier_points, pts):
        point.co = co
        point.handle_left_type = point.handle_right_type = 'AUTO'
    return bake(add(curve, ma))


def label(x, y, z, text, size, ma, angle=180, script=False, span=0, left=False):
    curve = b.data.curves.new('Print', 'FONT')
    curve.body = text
    curve.font = fonts[script]
    curve.size = size * (1 if script else 1.42)
    curve.align_x = 'LEFT' if left else 'CENTER'
    curve.align_y = 'CENTER'
    curve.resolution_u = 8 if fine else 3 if script else 1
    ob = add(curve, ma)
    if span:
        b.context.view_layer.update()
        ob.scale = (span / ob.dimensions.x,) * 3
    ob.location = (x, y, z)
    ob.rotation_euler.z = radians(angle)
    b.context.view_layer.update()
    ob = bake(ob)
    if script:
        # Joined letters overlap. Tiny height steps keep the overlaps from flickering.
        mesh = ob.data
        group = list(range(len(mesh.vertices)))

        def find(i):
            while group[i] != i:
                group[i] = group[group[i]]
                i = group[i]
            return i
        for edge in mesh.edges:
            group[find(edge.vertices[0])] = find(edge.vertices[1])
        roots = list(dict.fromkeys(find(i) for i in group))
        for vert in mesh.vertices:
            vert.co.z += roots.index(find(vert.index)) % 3 * .01 / ob.scale.z
    return ob


def facing(axis, x, y, z, w, h, depth, ma, r=0, be=0):
    """A box on a side wall, w across and h high, starting at the point and pointing along +x or +y."""
    ob = box(0, 0, 0, *((h, w) if axis == 'x' else (w, h)), depth, ma, r, be)
    ob.rotation_euler = (0, pi / 2, 0) if axis == 'x' else (-pi / 2, 0, 0)
    ob.location = (x, y, z)
    b.context.view_layer.update()
    return ob


# ---- Small components

def screw(x, y, z, r=1.5):
    disk(x, y, z, r, .85, 'steel', .28)
    disk(x, y, z + .83, r * .5, .04, 'dark', n=6)


def smd(x, y, z, w=1.6, h=.8, ma='chip'):
    box(x, y, z, w, h, .5, 'steel')
    box(x, y, z + .02, w * .6, h + .04, .52, ma)


def ic(x, y, z, w, h, pins, d=1.2, sides='xy'):
    box(x, y, z + .12, w, h, d, 'chip', .3, .1)
    for i in range(pins):
        at = (i - (pins - 1) / 2) * .8
        for s in (-1, 1):
            if 'x' in sides:
                box(x + s * (w / 2 + .5), y + at, z, 1.1, .36, .3, 'steel')
            if 'y' in sides:
                box(x + at, y + s * (h / 2 + .5), z, .36, 1.1, .3, 'steel')


def slider(x, y, z, turn=1):
    """Slide switch with its lever toward -y, or +y when turned."""
    box(x, y, z, 5.4, 2.4, 1.5, 'white', .2, .12)
    box(x + .9, y - turn * 1.75, z + .3, 1.7, 1.6, .9, 'tan', .15, .1)
    for i in (-2.1, -.7, .7, 2.1):
        box(x + i, y + turn * 1.6, z, .5, 1.1, .25, 'steel')


# ---- Parts

def hf_outline():
    """Antenna board with scalloped screw ears and the notch around the connector."""
    r = 2.35
    a = degrees(asin(2.25 / r))
    side = []
    for i, y in enumerate((-20, -15.5, -11, 11, 15.5, 20)):
        side += arc(PAD_X, y, r, -a, a, 5)
        if i == 2:
            side += [(7, -8.75), (6.2, -7.95), (6.2, 7.95), (7, 8.75)]
    return ([(8.2, -25)] + side + [(8.2, 25)] + arc(-37.4, 19.5, 5.5, 90, 180, 8)
            + arc(-37.4, -19.5, 5.5, 180, 270, 8))


def pads(z):
    for s in (-1, 1):
        for y in PADS:
            disk(PAD_X, s * y, z, 2.15, .05, 'gold')
            screw(PAD_X, s * y, z + .05)
    for s, name in ((1, 'HF'), (-1, 'LF')):
        box(6.9, s * 23.75, z, 3.2, 1.9, .02, 'gold')
        label(6.9, s * 23.75, z + .03, name, 1.5, 'dark')
        for y, net in zip(PADS, ('GND', 'RAW', 'PWR')):
            label(7.05, s * y + .7, z + .02, net, 1.2, 'ink')
            ribbon([(8.9, s * y - 1.2), (7.6, s * y - 1.1), (6.8, s * y - .6)], z + .02, .16, 'ink')
            ribbon([(7.5, s * y - .65), (6.8, s * y - .6), (6.95, s * y - 1.25)], z + .02, .16, 'ink')


def base():
    # Bottom shell. It is only a thin floor where the lid slides over it.
    prism(rounded(-42.6, 20, -25.5, 25.5, (0, 5.4, 5.4, 0)), 0, 1.2, 'case', .3)
    block = prism(rounded(16.9, 43.5, -27, 27, (2.5, .3, .3, 2.5)), 0, 3.6, 'case')
    cut(block, prism(rounded(15, 42.4, -25.9, 25.9, (1.6, 0, 0, 1.6)), 1.2, 4, 'case'),
        box(USB_X, 27, 2.5, 8.8, 4, 4, 'case'))
    bevel(block, .5)
    ring = disk(45.1, 0, .9, 3.45, 2.7, 'case', .9)
    cut(ring, disk(45.1, 0, 0, 1.4, 5, 'case', n=20), box(41, 0, 0, 4, 9, 5, 'case'))

    prism(rounded(-42.4, 42, -24.8, 24.8, (1.5, 5.3, 5.3, 1.5)), 1.2, PCB_TOP - 1.2, 'pcb')
    z = PCB_TOP
    # Threaded posts that carry the antenna.
    for s in (-1, 1):
        for y in PADS:
            disk(PAD_X, s * y, z, 1.9, .98, 'gold')
            disk(PAD_X, s * y, z + .98, .8, .01, 'dark')
    # Flex connector, white with a dark latch.
    box(9.8, 0, z, 5.8, 12.2, .8, 'white', .2, .1)
    box(9.6, 0, z + .8, 3.4, 9.6, .45, 'dark', .15, .1)
    for y in (-5.5, 5.5):
        box(9.8, y, z + .8, 5.8, 1.2, .5, 'white', .15, .08)
    # Micro USB on the long edge.
    facing('y', USB_X, 21.2, z + 1.4, 7.6, 2.7, 5.5, 'steel', .5, .1)
    facing('y', USB_X, 26.7, z + 1.4, 6.9, 2, .02, 'dark', .4)
    facing('y', USB_X, 26.6, z + 1.65, 4.6, .55, .16, 'gray', .1)
    # Status lights and the button's switch, below the control cover.
    for y in MODE_LEDS + POWER_LEDS:
        smd(40, y, z, 1.7, .9, 'cream')
    for y in (18.5, -19.4):
        box(BUTTON_X, y, z, 4.4, 4.4, 1.6, 'steel', .3, .1)
        disk(BUTTON_X, y, z + 1.6, 1.4, 1.2, 'chip')
    # Processor, FPGA, flash, SIM slot and passives. Illustrative.
    ic(-22, -9, z, 10, 10, 11)
    ic(-23, 10.5, z, 13, 13, 15)
    ic(-4, 13, z, 5, 4, 4, sides='y')
    ic(-4, -15, z, 5, 4, 4, sides='y')
    ic(29, -4, z, 5, 5, 5)
    box(-4, -1, z, 11, 12.6, 1.3, 'steel', .4, .1)
    box(-4.4, -1, z + 1.3, 7.4, 8.6, .03, 'gold', .8)
    rnd = random.Random(5)
    for x0, x1, y0, y1 in ((-39, -33, -18, 18), (-14, -10.5, -20, 20), (1, 4.5, -21, 21), (17, 23, -14, 13), (34, 37, -18, 17)):
        y = y0
        while y < y1:
            for x in range(int(x0), int(x1), 3):
                if rnd.random() < .6:
                    smd(x + 1, y, z, 1.7, .9, rnd.choice(('chip', 'tan', 'gray')))
            y += 2.6


def panel():
    """Control cover over the lights and button. The Blue Shark replaces it."""
    ob = prism(rounded(16.9, 43.5, -27, 27, (2.5, .3, .3, 2.5)), 3.6, 6.4, 'case')
    prism(rounded(13.8, 18, -25.6, 25.6, .6), 3.6, 4.6, 'case', .4)  # The lid closes over this lip.

    def scoop(s):
        def path(r):
            pts = arc(BUTTON_X, 17.9, r, 180, 360, 10) + [(BUTTON_X + r, 28.5), (BUTTON_X - r, 28.5)]
            return pts if s > 0 else [(x, -y) for x, y in reversed(pts)]
        return prism(path(3.5), 8.8, 1.3, 'case', top=path(4.7))
    cut(ob, prism(rounded(18, 42.3, -25.8, 25.8, 1.4), 3, 5, 'case'), scoop(1), scoop(-1),
        box(USB_X, 27, 3, 8.8, 4, 3.4, 'case'))
    bevel(ob, .35)
    disk(BUTTON_X, 18.5, 8.3, 1.85, 1.35, 'cream', .25)
    disk(BUTTON_X, -19.4, 8.3, 1.8, .66, 'metal', .1)
    disk(BUTTON_X, -19.4, 8.96, 1.25, .03, 'dark')
    z = 10
    for y in MODE_LEDS + POWER_LEDS:
        disk(40, y, z, 1.28, .02, 'dark')
        disk(40, y, z + .02, 1.1, .16, 'lens', .1)
    for y, name in zip(MODE_LEDS, 'ABCD'):
        label(37, y, z + .02, name, 2.3, 'white')
    ribbon([(38.7, POWER_LEDS[0]), (37.9, POWER_LEDS[0]), (37.9, POWER_LEDS[3]), (38.7, POWER_LEDS[3])], z + .02, .2, 'white')
    for y in POWER_LEDS[1:3]:
        ribbon([(38.7, y), (37.9, y)], z + .02, .2, 'white')
    ribbon(arc(36.4, -11.75, .95, -60, 240, 10), z + .02, .24, 'white')
    ribbon([(36.4, -13.1), (36.4, -11.8)], z + .02, .24, 'white')


def hf():
    prism(hf_outline(), HF_TOP - 1, 1, 'board', .1)
    z = HF_TOP + .01
    pads(z)
    for i in range(3):
        q = .6 + i * .62
        x0 = -6.5 - i * .5
        curl = arc(x0, 25 - q - 1.6, 1.6, 20, 90, 3)
        path = curl + arc(-37.4, 19.5, 5.5 - q, 90, 180, 8) + arc(-37.4, -19.5, 5.5 - q, 180, 270, 8)
        ribbon(path + [(x, -y) for x, y in reversed(curl)], z + .01, .36, 'gold')
    for x, line in zip((-25.4, -27.8, -30.2, -32.6),
                       ('HF_ANT_2.3uH±5%', 'Dual pocket ANT V6', 'Center Freq:13.56M', 'PROXGRIND')):
        label(x, 11, z + .02, line, 2.04, 'white', -90, left=True)
    label(1.2, -24.3, z + .02, '03180927', 1, 'white')
    # Tuning parts and posts that the LF board covers.
    for x in (-.7, -11.1):
        for y in (-17.4, 17.4):
            disk(x, y, z, 1.6, .75, 'steel', .1)
            disk(x, y, z + .75, .85, .02, 'dark')
    for x, y in ((-3.6, -10.6), (-3.6, -3)):
        box(x, y, z, 2.2, 5, .75, 'white', .15, .08)
        box(x + 1.5, y + .7, z, .9, 1.5, .6, 'dark', .1)
    for x, y in ((-3.6, -15.4), (-1.4, -14.6), (-7.6, -6.5), (-7.2, 6.4), (-7.2, 8), (-5, 7.2)):
        smd(x, y, z, 1.9, 1, 'gray')


def lf():
    x0, x1, half = -17.6, 5.5, 23.7
    prism(rounded(x0, x1, -half, half, 2.5), LF_TOP - .8, .8, 'board', .08)
    z = LF_TOP + .01
    q = .45
    ribbon(rounded(x0 + q, x1 - q, q - half, half - q, 2.5 - q), z, .42, 'gold', True)
    for x in (-.7, -11.1):
        for y in (-17.4, 17.4):
            screw(x, y, z, 1.35)
    label(-.1, -3, z + .01, 'Proxmark3', 6, 'ink', -90, True, 20)
    label(-7.2, .4, z + .01, 'Iceman Collection', 6, 'ink', -90, True, 28)
    label(-10.9, .5, z + .01, 'x', 3, 'ink', -90, True, 1.9)
    label(-13.6, .2, z + .01, 'Proxgrind', 6, 'ink', -90, True, 17.8)
    # Windmill: four sails over a tower. It stands toward +x.
    cx, cy = 1.6, 11.2

    def at(u, v):
        return cx + v * .94, cy - u * .94
    sails = []
    for turn in (45, 135, 225, 315):
        c, s = cos(radians(turn)), sin(radians(turn))
        sails += [at(c * u - s * v, s * u + c * v) for u, v in ((.85, -.85), (3.1, -.85), (3.1, .85))]
    ribbon(sails, z + .01, .42, 'ink', True)
    ribbon([at(*p) for p in ((-1.15, -2.3), (-2.6, -5.9), (2.6, -5.9), (1.15, -2.3))], z + .02, .45, 'ink', True)
    ribbon([at(*p) for p in ((0, -3.3), (-.95, -4.8), (.95, -4.8))], z + .01, .3, 'ink', True)


def cover():
    ob = prism(rounded(-43.5, 16.7, -27, 27, (.2, 6.5, 6.5, .2), 8), 0, 10, 'case')
    cut(ob, prism(rounded(-42.95, 18, -25.75, 25.75, (0, 6, 6, 0), 8), -1, 10.05, 'case'))
    bevel(ob, .45)


def cell():
    x, y, z = 29.5, -4, 5.4
    box(x, y, z, 26, 36, 5, 'foil', 1.6, .9)
    box(x, y, z + 2.3, 26.6, 36.6, .3, 'foil', 1.2)
    box(x, y - 16.6, z - .05, 26.1, 3.6, 5.1, 'tape', 1, .4)
    for wx, ma in ((19.4, 'red'), (21.2, 'dark')):
        wire([(wx, y - 17.6, z + 3), (wx - .3, y - 20, z + 3.8), (wx - 1, y - 20.6, z + 6)], .5, ma)
    label(x, y + 2, z + 5.02, '3.7V  400mAh', 2.6, 'gray')
    label(x, y - 14.8 + 18, z + 5.02, 'Li-Po', 2.6, 'gray')


def battery():
    """Blue Shark: a metal shell over the control end, with a glass window and cooling fins."""
    top = MODULE_TOP
    x0, x1 = 16.7, 43.5
    ob = prism(rounded(x0, x1, -27.2, 27.2, (2.5, 1.6, 1.6, 2.5), 6), 3.6, top - 3.6, 'metal')
    prism(rounded(14.1, 18, -25.7, 25.7, 1), 3.6, 3.4, 'metal', .5)
    window = (17.35, 42.75, -26.4, 15)
    tools = [prism(rounded(x0 + 1.2, x1 - 1.2, -26, 26, 1.4, 4), 3, 9.1, 'metal'),
             prism(rounded(*window, 1.7), 11.7, 6, 'metal')]
    # Grooves between the fins, open at the end. Four stop short to make room for the button.
    for i in range(12):
        x = 41 - i * 2.06
        y = 23 if abs(x - BUTTON_X) < 3.5 else 17.5
        tools.append(prism(arc(x, y, .62, 180, 360, 5) + [(x + .62, 28), (x - .62, 28)], top - 3.3, 5, 'metal'))
    # The fins curve down over the end face.
    curve = [(23.6, .3), (23.6, 0), (25.1, -.35), (26.3, -1.2), (27, -2.4), (27.2, -3.3), (27.8, -3.3), (27.8, .3)]
    n = len(curve)
    wedge = b.data.meshes.new('wedge')
    wedge.from_pydata([(x, y, top + z) for x in (13, 45) for y, z in curve], [],
                      [tuple(reversed(range(n))), tuple(range(n, 2 * n))]
                      + [(i, (i + 1) % n, (i + 1) % n + n, i + n) for i in range(n)])
    tools.append(add(wedge, 'metal'))
    port = prism([(USB_X + 4.3, -3), (USB_X - 4.3, -3), (USB_X - 4.3, -5.4), (USB_X - 3, -6.5), (USB_X + 4.3, -6.5)],
                 0, 3, 'metal')
    port.rotation_euler.x = -pi / 2
    port.location.y = 25.5
    tools.append(port)
    for x in (34.6, 24.6):
        tools.append(prism([(x - 2.8, -28), (x + 2.8, -28), (x + 2.8, -26), (x - 2.8, -26)], top - 2.2, 3, 'metal',
                           top=[(x - 3.8, -28), (x + 3.8, -28), (x + 3.8, -26), (x - 3.8, -26)]))
    tools.append(disk(BUTTON_X, 18.4, top - 2.2, 2.7, 4, 'metal'))
    cut(ob, *tools)
    bevel(ob, .22, 1)
    disk(BUTTON_X, 18.4, top - 2.6, 1.95, 2.3, 'steel', .2)

    z = top - 3.1
    x, y = (window[0] + window[1]) / 2, (window[2] + window[3]) / 2
    w, h = window[1] - window[0], window[3] - window[2]
    box(x, y, z - .8, w, h, .8, 'board', 1.6)
    box(x, y, top - .75, w - .1, h - .1, .7, 'glass', 1.6)
    ribbon(rounded(window[0] + .2, window[1] - .2, window[2] + .2, window[3] - .2, 1.5), top - .03, .22, 'edge', True)

    # Switches and their labels.
    for x, name in ((34.6, 'Battery'), (24.6, 'BTpower')):
        slider(x, -23.8, z)
        ribbon([(x + 3.9, -21.3), (x + 3.9, -16.7), (x - 3.9, -16.7), (x - 3.9, -21.3)], z + .02, .32, 'ink')
        label(x, -20.3, z + .02, 'ON/OFF', 1.7, 'ink')
        label(x, -18.3, z + .02, name, 1.7, 'ink')
    label(35.2, -15, z + .02, '3.7V 400mAh', 1.35, 'ink')
    label(24, -14.9, z + .02, 'CHARGE', 1.35, 'ink')
    smd(23.6, -12.8, z, 2.4, 1.5, 'cream')

    # Bluetooth module with a printed antenna, castellated edges and two chips.
    x0, x1, y0, y1 = 27.7, 40.8, -13.3, 13.7
    box((x0 + x1) / 2, (y0 + y1) / 2, z, x1 - x0, y1 - y0, .8, 'green', .15)
    z += .81
    meander = []
    for i in range(5):
        x = x1 - 1.1 - i * 2.4
        meander += [(x, y0 + 4.6), (x, y0 + .8), (x - 1.2, y0 + .8), (x - 1.2, y0 + 4.6)]
    ribbon(meander, z, .6, 'gold')
    label(34.3, -7.7, z, 'www.hc01.com', 1.7, 'white')
    label(32.2, -5.6, z, 'HC', 2.2, 'white')
    for i in range(13):
        y = 12.6 - i * 1.5
        for x, s in ((x1, 1), (x0, -1)):
            box(x - s * .55, y, z - .8, 1.3, .85, .84, 'gold')
            disk(x - s * 1.3, y, z, .36, .06, 'steel')
    for x, y, w, h in ((32.7, 1.6, 7.6, 7.8), (32.8, 10, 7.4, 5.8)):
        box(x, y, z, w, h, .95, 'chip', .15, .08)
        q = rounded(x - w / 2 - .4, x + w / 2 + .4, y - h / 2 - .4, y + h / 2 + .4, 0)
        for i in range(4):
            c, n, p = q[i], q[i - 1], q[(i + 1) % 4]
            ribbon([(c[0] + (o[0] - c[0]) * .16, c[1] + (o[1] - c[1]) * .16) if k != 1 else c
                    for k, o in enumerate((n, c, p))], z, .16, 'white')
    box(38.2, -.8, z, 2.3, 3.4, .8, 'steel', .3, .1)
    box(38.2, -.8, z, 2.7, 3.8, .3, 'gold', .3)
    for x, y in ((38.2, -5.6), (38.2, -4), (35.6, -4.4), (29.6, -4.2), (38.4, 2.8), (38.4, 5.2), (38.5, 8.4), (38.5, 9.9), (38.5, 11.4)):
        smd(x, y, z, 1.7, .85, 'chip' if y > 4 else 'tan')
        ribbon(rounded(x - 1.15, x + 1.15, y - .68, y + .68, 0), z, .12, 'white', True)

    # Flex connector to the reader, wires, status light and passives.
    z = top - 3.1
    box(21.3, -.3, z, 2.8, 10.4, 1.7, 'cream', .15, .12)
    for y in (-5.7, 5.1):
        box(21.2, y, z, 5, 1.3, 1.7, 'cream', .15, .12)
    box(19.5, -.3, z, 1, 9.6, .9, 'chip')
    for i in range(16):
        box(23.5, -5.1 + i * .64, z, 1.8, .3, .3, 'gold')
    wire([(19.3, -25, z + .7), (19.7, -20.5, z + 1.1), (18.8, -15, z + 1), (19.4, -9.4, z + .6)], .65, 'red')
    wire([(18.3, -25, z + .6), (18.4, -19, z + .7), (18, -13, z + .6), (18.6, -8, z + .5)], .4, 'dark')
    ribbon([(24.4, 10.4), (25.4, 11), (25.4, 12.7), (24.4, 13.3), (19.2, 13.3), (18.2, 12.7), (18.2, 11), (19.2, 10.4)],
           z + .02, .25, 'ink')
    label(23.9, 11.85, z + .02, 'BT', 1.3, 'ink')
    label(19.3, 11.85, z + .02, 'ST', 1.3, 'ink')
    smd(21.6, 11.85, z, 1.9, 1.3, 'lit')
    rnd = random.Random(8)
    for x, y in ((26.2, -12.4), (26.3, -10.6), (26.3, -8.6), (26.3, -6.8), (26, 7), (26, 8.6), (23.4, 8.6), (21.2, 8.7),
                 (18.9, 8.5), (18.9, 7.1), (21, -8), (23.3, -8.2), (23.6, -10.2), (21.2, -10.6)):
        smd(x, y, z, 1.6, .9, rnd.choice(('chip', 'tan', 'gray')))

    # Light pipes low on the lanyard side. Power lights are lit in the photo.
    for y in MODE_LEDS + POWER_LEDS:
        for r, start, ma in ((1.4, 43.44, 'dark'), (1.2, 43.46, 'lit' if y < 0 else 'lens')):
            ob = disk(0, 0, 0, r, .1 if ma == 'dark' else .3, ma, 0 if ma == 'dark' else .1)
            ob.rotation_euler.y = pi / 2
            ob.location = (start, y, 5.2)
            b.context.view_layer.update()
    # Stiffened end of the flex cable, plugged into the reader.
    box(10.7, 0, 3.95, 6.2, 9.2, .3, 'white', .1)
    label(9.8, 0, 4.27, 'M', 2, 'blue', -90)


# ---- Assembly

PARTS = {'base': base, 'panel': panel, 'hf': hf, 'lf': lf, 'cell': cell, 'battery': battery, 'cover': cover}


def build(detail=False, names=tuple(PARTS)):
    """Start an empty scene and model each part as one mesh. All share the same origin."""
    global fine
    fine = detail
    b.ops.wm.read_factory_settings(use_empty=True)
    materials()
    root = Path(os.getenv('FONT_DIR', '/usr/share/fonts'))
    script = os.getenv('SCRIPT_FONT') or root / 'opentype/urw-base35/Z003-MediumItalic.otf'
    fonts[:] = [b.data.fonts.load(str(f)) for f in (root / 'truetype/dejavu/DejaVuSansMono-Bold.ttf', script)]
    scene = b.context.scene
    parts = {}
    for name in names:
        before = set(scene.objects)
        PARTS[name]()
        group = [ob for ob in scene.objects if ob not in before]
        b.ops.object.select_all(action='DESELECT')
        for ob in group:
            ob.select_set(True)
        b.context.view_layer.objects.active = group[0]
        if len(group) > 1:
            b.ops.object.join()
        ob = b.context.active_object
        b.ops.object.transform_apply(location=True, rotation=True, scale=True)
        ob.name = ob.data.name = name
        # Round the bevels and corners but keep the broad faces flat.
        ob.data.shade_smooth()
        ob.data.set_sharp_from_angle(angle=radians(38))
        mod = ob.modifiers.new('Normals', 'WEIGHTED_NORMAL')
        mod.keep_sharp = True
        parts[name] = bake(ob)
    return parts
