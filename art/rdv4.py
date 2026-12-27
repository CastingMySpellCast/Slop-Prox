"""Render the still of the RDV4 with its lid off and the Blue Shark fitted.

    blender -b -P art/rdv4.py

Needs Blender 4.3 or newer. Without Blender, install the bpy package from PyPI
and run this file with that Python instead. The PNG is checked in, so the
Android build needs neither. Set OUT for a different output path, and WIDTH or
SAMPLES for a quick preview. See reader.py for the geometry and font settings.
"""
import os
import sys
from pathlib import Path

import bpy as b
from mathutils import Vector

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here))
import reader  # noqa: E402

reader.build(detail=True, names=('base', 'hf', 'lf', 'cell', 'battery'))

s = b.context.scene
s.render.engine = 'CYCLES'
s.cycles.samples = int(os.getenv('SAMPLES', '48'))
s.cycles.use_denoising = True
s.cycles.max_bounces = 4
s.cycles.sample_clamp_indirect = 1.1
s.cycles.transparent_max_bounces = 6
s.render.film_transparent = True
s.render.resolution_x = int(os.getenv('WIDTH', '1200'))
s.render.resolution_y = int(s.render.resolution_x * .55)
s.render.resolution_percentage = 100
s.render.filepath = os.getenv('OUT', str(here.parent / 'app/src/main/res/drawable-nodpi/rdv4.png'))
s.render.image_settings.file_format = 'PNG'
s.render.image_settings.color_mode = 'RGBA'
s.render.image_settings.compression = 100
s.world = b.data.worlds.new('Studio')
if not s.world.node_tree:
    s.world.use_nodes = True
background = s.world.node_tree.nodes['Background']
background.inputs[0].default_value = (.58, .65, .78, 1)
background.inputs[1].default_value = .67
s.view_settings.view_transform = 'AgX'
s.view_settings.exposure = -.1
s.view_settings.look = 'AgX - Medium High Contrast'

# Mostly clear glass with a faint reflection.
glass = reader.mats['glass'].node_tree
mix = glass.nodes.new('ShaderNodeMixShader')
mix.inputs[0].default_value = .065
glass.links.new(glass.nodes.new('ShaderNodeBsdfTransparent').outputs[0], mix.inputs[1])
glass.links.new(glass.nodes['Principled BSDF'].outputs[0], mix.inputs[2])
glass.links.new(mix.outputs[0], glass.nodes['Material Output'].inputs[0])


def aim(ob, at, target):
    s.collection.objects.link(ob)
    ob.location = at
    ob.rotation_euler = (Vector(target) - Vector(at)).to_track_quat('-Z', 'Y').to_euler()


for at, size, power, color in (
        ((62, 48, 125), 92, 160000, (1, .9, .8)),
        ((-92, 34, 87), 75, 98000, (.88, .93, 1)),
        ((16, -64, 50), 66, 71000, (.76, .84, 1)),
        ((-15, 90, 16), 72, 27000, (.96, .98, 1))):
    lamp = b.data.lights.new('Softbox', 'AREA')
    lamp.shape = 'DISK'
    lamp.size = size
    lamp.energy = power
    lamp.color = color
    aim(b.data.objects.new('Softbox', lamp), at, (0, 0, 4))

# Same side as the viewer's default camera, with the lanyard loop on the left.
camera = b.data.cameras.new('Product')
camera.type = 'ORTHO'
camera.ortho_scale = 106
s.camera = b.data.objects.new('Product', camera)
aim(s.camera, (50, 180, 170), (1.2, 0, 1.6))
b.ops.render.render(write_still=True)
