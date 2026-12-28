"""Export the reader for the interactive viewer.

    blender --background --factory-startup --python-exit-code 1 -P art/viewer_model.py

Needs Blender 4.3 or newer. Without Blender, install the bpy package from PyPI
and run this file with that Python instead. See reader.py for the dimensions,
their sources and the font settings. Set OUT for a different output path.
"""
import os
import sys
from pathlib import Path

import bpy as b

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here))
import reader  # noqa: E402

output = Path(os.getenv('OUT', here.parent / 'app/src/main/assets/viewer/reader.glb'))
parts = reader.build()
# Standard glTF alpha blending. The viewer turns off depth writes for it.
glass = reader.mats['glass']
glass.node_tree.nodes['Principled BSDF'].inputs['Alpha'].default_value = .13
glass.surface_render_method = 'BLENDED'
glass.use_backface_culling = True

# The viewer moves and colors each part by name, so keep one mesh for each.
assert {ob.name for ob in b.context.scene.objects} == set(reader.PARTS)
b.ops.export_scene.gltf(filepath=str(output), export_format='GLB', export_yup=False,
                        export_animations=False, export_cameras=False, export_lights=False,
                        export_tangents=False, export_texcoords=False, export_skins=False)
for name, ob in parts.items():
    ob.data.calc_loop_triangles()
    print(f'{name:8} {len(ob.data.loop_triangles):6} triangles')
print('GLB:', output, output.stat().st_size)
