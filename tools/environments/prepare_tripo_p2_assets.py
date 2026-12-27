"""
Tripo Smart Mesh P2.0 (Native Quad + 4K Delighted Albedo + Native PBR) Asset Prep
for 飞牛影视 PICO Spatial (v7).

Design principles:
  - ZERO destructive Blender decimation on hero assets: preserves 100% of Tripo P2.0's
    clean native topology, smooth shading normals, and clean Smart UV islands.
  - ZERO procedural overwrites of Tripo's artist-quality BaseColor, Normal, Roughness,
    or Metallic maps.
  - Downsamples 4K source textures cleanly (Lanczos) to VR Nyquist sweet-spot resolutions
    (1K-2K BaseColor JPG, lossless 1K OpenGL Normal PNG, lossless 1K ORM PNG) to slash
    GLB size & Adreno 840 bandwidth while keeping dual-4K Micro-OLED detail razor-sharp.
  - Bakes pure local geometric contact AO (`0.40m`) directly onto Tripo's EXISTING UV map
    into the ORM Red channel (`R = Local Contact AO, G = Tripo Roughness, B = Tripo Metallic`).
  - Reserves geometry for closed armrests and recessed cup holders on the IMAX far
    LOD (750 tris max). The room builder bakes it into one diffuse atlas.
  - Renders 2-angle studio PBR QA sheets (front + 3/4 + compass) so exact facing axes and
    surface quality are visually verified before scene assembly.

Usage:
  blender --background --python prepare_tripo_p2_assets.py -- all
"""

import math
import os
import sys
import numpy as np
import bpy
import bmesh
from mathutils import Vector, Euler

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, "..", ".."))
RAW_DIR = os.path.join(SCRIPT_DIR, "assets", "tripo_p2")
OUT_DIR = os.path.join(REPO_ROOT, ".scratch", "tripo_p2_clean")
TEX_DIR = os.path.join(OUT_DIR, "tex")
QA_DIR = os.path.join(OUT_DIR, "qa")

os.makedirs(OUT_DIR, exist_ok=True)
os.makedirs(TEX_DIR, exist_ok=True)
os.makedirs(QA_DIR, exist_ok=True)

# (source_stem, out_name, decimate_target_tris_or_0, col_res, nrm_res, orm_res)
ASSET_SPECS = [
    ("ph_sofa",         "ph_sofa",         0,    2048, 1024, 1024),
    ("ph_lounge_chair", "ph_lounge_chair", 0,    2048, 1024, 1024),
    ("ph_coffee_table", "ph_coffee_table", 0,    2048, 1024, 1024),
    ("ph_floor_lamp",   "ph_floor_lamp",   0,    1024, 1024, 1024),
    ("ph_olive_tree",   "ph_olive_tree",   0,    1024, 1024, 1024),
    ("imax_seat",       "imax_seat_hero",  0,    2048, 1024, 1024),
    ("imax_seat",       "imax_seat_far",   746,   512,  512,  512),
]


def setup_scene():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.engine = 'CYCLES'
    scene.cycles.device = 'GPU'
    scene.cycles.use_denoising = True
    scene.cycles.denoiser = 'OPENIMAGEDENOISE'
    scene.view_settings.view_transform = 'AgX'
    try:
        scene.view_settings.look = 'AgX - Medium High Contrast'
    except Exception:
        pass
    prefs = bpy.context.preferences.addons['cycles'].preferences
    for backend in ('OPTIX', 'CUDA'):
        try:
            prefs.compute_device_type = backend
            prefs.get_devices()
            gpus = [d for d in prefs.devices if d.type == backend]
            if gpus:
                for d in prefs.devices:
                    d.use = (d.type == backend)
                break
        except Exception:
            continue
    world = bpy.data.worlds.new("QAWorld")
    scene.world = world
    bg = world.node_tree.nodes.get("Background")
    if bg:
        bg.inputs["Color"].default_value = (0.06, 0.07, 0.09, 1.0)
        bg.inputs["Strength"].default_value = 0.35


def _get_or_create_gltf_output_group():
    grp = bpy.data.node_groups.get("glTF Material Output")
    if grp is None:
        grp = bpy.data.node_groups.new("glTF Material Output", 'ShaderNodeTree')
        grp.interface.new_socket(name="Occlusion", in_out='INPUT', socket_type='NodeSocketFloat')
    return grp


def _find_upstream_image(socket):
    """Walks shader links upstream to find the first ShaderNodeTexImage."""
    visited = set()
    stack = [socket]
    while stack:
        sock = stack.pop()
        if not sock or not sock.is_linked:
            continue
        for link in sock.links:
            node = link.from_node
            if node in visited:
                continue
            visited.add(node)
            if node.type == 'TEX_IMAGE' and node.image is not None:
                return node.image
            for inp in node.inputs:
                if inp.is_linked:
                    stack.append(inp)
    return None


def _img_to_rgba_np(img, target_res: int) -> np.ndarray:
    """Copies a Blender image, scales cleanly to target_res x target_res, returns float32 (H, W, 4)."""
    dup = img.copy()
    try:
        if dup.size[0] != target_res or dup.size[1] != target_res:
            dup.scale(target_res, target_res)
        pixels = np.empty(target_res * target_res * 4, dtype=np.float32)
        dup.pixels.foreach_get(pixels)
        return pixels.reshape((target_res, target_res, 4))
    finally:
        bpy.data.images.remove(dup, do_unlink=True)


def _save_resized_srgb_jpg(src_img, path: str, target_res: int, quality: int = 92):
    """Saves an sRGB image at target_res with ZERO double-gamma transform."""
    dup = src_img.copy()
    try:
        if dup.size[0] != target_res or dup.size[1] != target_res:
            dup.scale(target_res, target_res)
        dup.filepath_raw = path
        dup.file_format = 'JPEG'
        # `dup.save()` writes exact sRGB image buffer without applying Cycles View Transform!
        dup.save(quality=quality)
    except TypeError:
        dup.save()
    finally:
        bpy.data.images.remove(dup, do_unlink=True)


def _save_linear_png(arr_rgba: np.ndarray, path: str):
    h, w = arr_rgba.shape[:2]
    img = bpy.data.images.new(os.path.basename(path), width=w, height=h, alpha=False, float_buffer=False)
    img.colorspace_settings.name = 'Non-Color'
    img.pixels.foreach_set(np.ascontiguousarray(arr_rgba, dtype=np.float32).ravel())
    img.filepath_raw = path
    img.file_format = 'PNG'
    img.save()
    bpy.data.images.remove(img, do_unlink=True)


def remove_flat_floor_wire_islands(obj):
    """Removes strictly flat stray power-cord loops lying on the floor (max_z < 5% of height)
    while keeping 100% of the lamp's marble base, stem, and dome intact."""
    bm = bmesh.new()
    bm.from_mesh(obj.data)
    bmesh.ops.remove_doubles(bm, verts=bm.verts, dist=1e-4)
    bm.verts.ensure_lookup_table()
    zs = [v.co.z for v in bm.verts]
    if not zs:
        bm.free()
        return
    min_z, max_z = min(zs), max(zs)
    h = max(max_z - min_z, 1e-4)
    z_thresh = min_z + 0.06 * h

    visited = set()
    to_delete = []
    for v in bm.verts:
        if v.index in visited:
            continue
        comp = []
        stack = [v]
        visited.add(v.index)
        while stack:
            cur = stack.pop()
            comp.append(cur)
            for e in cur.link_edges:
                ov = e.other_vert(cur)
                if ov.index not in visited:
                    visited.add(ov.index)
                    stack.append(ov)
        comp_max_z = max(cv.co.z for cv in comp)
        if comp_max_z < z_thresh:
            to_delete.extend(comp)
    if to_delete:
        print(f"[P2 Prep] Removed {len(to_delete)} flat floor-cord verts from {obj.name}")
        bmesh.ops.delete(bm, geom=to_delete, context='VERTS')
        bm.to_mesh(obj.data)
        obj.data.update()
    bm.free()


def bake_local_ao_np(obj, res: int) -> np.ndarray:
    """Bakes pure local geometric contact AO directly on the asset's EXISTING Tripo UV map."""
    scene = bpy.context.scene
    orig_mats = list(obj.data.materials)

    ao_img = bpy.data.images.new("TempLocalAO", width=res, height=res, alpha=False, float_buffer=False)
    ao_img.colorspace_settings.name = 'Non-Color'

    ao_mat = bpy.data.materials.new("TempAOBakeMat")
    nt = ao_mat.node_tree
    nt.nodes.clear()
    out = nt.nodes.new("ShaderNodeOutputMaterial")
    emit = nt.nodes.new("ShaderNodeEmission")
    ao = nt.nodes.new("ShaderNodeAmbientOcclusion")
    ao.samples = 16
    ao.only_local = True
    ao.inputs["Distance"].default_value = 0.38
    gamma = nt.nodes.new("ShaderNodeGamma")
    gamma.inputs["Gamma"].default_value = 1.15  # Gentle, natural contact crease contrast
    nt.links.new(ao.outputs["AO"], gamma.inputs["Color"])
    nt.links.new(gamma.outputs["Color"], emit.inputs["Color"])
    nt.links.new(emit.outputs["Emission"], out.inputs["Surface"])

    tex_node = nt.nodes.new("ShaderNodeTexImage")
    tex_node.image = ao_img
    nt.nodes.active = tex_node

    obj.data.materials.clear()
    obj.data.materials.append(ao_mat)

    bpy.ops.object.select_all(action='DESELECT')
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj

    scene.cycles.samples = 32
    scene.cycles.use_denoising = False
    scene.render.bake.use_selected_to_active = False
    scene.render.bake.margin = max(6, res // 128)
    bpy.ops.object.bake(type='EMIT')

    pixels = np.empty(res * res * 4, dtype=np.float32)
    ao_img.pixels.foreach_get(pixels)
    ao_r = np.clip(pixels.reshape((res, res, 4))[:, :, 0], 0.0, 1.0)

    obj.data.materials.clear()
    for m in orig_mats:
        obj.data.materials.append(m)
    bpy.data.materials.remove(ao_mat, do_unlink=True)
    bpy.data.images.remove(ao_img, do_unlink=True)
    return ao_r


def build_single_pbr_material(out_name: str, bc_path: str, nrm_path: str, orm_path: str):
    mat = bpy.data.materials.new(f"M_P2_{out_name}")
    mat.use_backface_culling = True
    nt = mat.node_tree
    nt.nodes.clear()
    out = nt.nodes.new("ShaderNodeOutputMaterial")
    bsdf = nt.nodes.new("ShaderNodeBsdfPrincipled")
    nt.links.new(bsdf.outputs["BSDF"], out.inputs["Surface"])

    uv_node = nt.nodes.new("ShaderNodeUVMap")
    uv_node.uv_map = "UVMap"

    t_bc = nt.nodes.new("ShaderNodeTexImage")
    t_bc.image = bpy.data.images.load(bc_path, check_existing=False)
    t_bc.image.colorspace_settings.name = 'sRGB'
    t_bc.extension = 'EXTEND'
    nt.links.new(uv_node.outputs["UV"], t_bc.inputs["Vector"])
    nt.links.new(t_bc.outputs["Color"], bsdf.inputs["Base Color"])

    t_orm = nt.nodes.new("ShaderNodeTexImage")
    t_orm.image = bpy.data.images.load(orm_path, check_existing=False)
    t_orm.image.colorspace_settings.name = 'Non-Color'
    t_orm.extension = 'EXTEND'
    nt.links.new(uv_node.outputs["UV"], t_orm.inputs["Vector"])

    sep = nt.nodes.new("ShaderNodeSeparateColor")
    nt.links.new(t_orm.outputs["Color"], sep.inputs["Color"])
    nt.links.new(sep.outputs["Green"], bsdf.inputs["Roughness"])
    nt.links.new(sep.outputs["Blue"], bsdf.inputs["Metallic"])

    gltf_grp = nt.nodes.new("ShaderNodeGroup")
    gltf_grp.node_tree = _get_or_create_gltf_output_group()
    nt.links.new(sep.outputs["Red"], gltf_grp.inputs["Occlusion"])

    if nrm_path:
        t_nrm = nt.nodes.new("ShaderNodeTexImage")
        t_nrm.image = bpy.data.images.load(nrm_path, check_existing=False)
        t_nrm.image.colorspace_settings.name = 'Non-Color'
        t_nrm.extension = 'EXTEND'
        nt.links.new(uv_node.outputs["UV"], t_nrm.inputs["Vector"])

        nrm_node = nt.nodes.new("ShaderNodeNormalMap")
        nrm_node.uv_map = "UVMap"
        nrm_node.inputs["Strength"].default_value = 1.0
        nt.links.new(t_nrm.outputs["Color"], nrm_node.inputs["Color"])
        nt.links.new(nrm_node.outputs["Normal"], bsdf.inputs["Normal"])
    return mat


def render_qa_views(obj, out_name: str, bounds):
    w, d, h = bounds
    span = max(w, d, h, 0.5)
    scene = bpy.context.scene
    scene.cycles.samples = 48
    scene.cycles.use_denoising = True
    scene.render.resolution_x = 960
    scene.render.resolution_y = 720
    scene.render.image_settings.file_format = 'PNG'

    # Calibrated studio 3-point key/fill/rim lighting (true color fidelity!)
    lights = []
    for lname, pos, energy, col in (
        ("Key", (span * 1.6, -span * 1.8, span * 1.9), 52.0 * span * span, (1.0, 0.94, 0.86)),
        ("Fill", (-span * 1.7, -span * 1.2, span * 1.1), 20.0 * span * span, (0.72, 0.84, 1.0)),
        ("Rim", (0.0, span * 1.8, span * 1.5), 32.0 * span * span, (1.0, 0.86, 0.72)),
    ):
        ld = bpy.data.lights.new(lname, type='AREA')
        ld.energy = energy
        ld.color = col
        ld.size = span * 0.8
        lo = bpy.data.objects.new(lname, ld)
        lo.location = Vector(pos)
        lo.rotation_euler = (Vector((0, 0, h * 0.45)) - Vector(pos)).normalized().to_track_quat('-Z', 'Y').to_euler()
        bpy.context.scene.collection.objects.link(lo)
        lights.append(lo)

    cam_d = bpy.data.cameras.new("QACam")
    cam_d.lens = 45.0
    cam_o = bpy.data.objects.new("QACam", cam_d)
    bpy.context.scene.collection.objects.link(cam_o)
    scene.camera = cam_o

    tgt = Vector((0.0, 0.0, h * 0.46))
    # View 1: Front-right 3/4 from Blender -Y (so we immediately see whether front faces -Y or +X/+Y!)
    dist = span * 1.85
    for tag, eye in (
        ("front_negY", Vector((0.0, -dist, h * 0.52))),
        ("three_quarter", Vector((dist * 0.72, -dist * 0.72, h * 0.72))),
    ):
        cam_o.location = eye
        cam_o.rotation_euler = (tgt - eye).normalized().to_track_quat('-Z', 'Y').to_euler()
        scene.render.filepath = os.path.join(QA_DIR, f"{out_name}_{tag}.png")
        bpy.ops.render.render(write_still=True)

    for lo in lights:
        bpy.data.objects.remove(lo, do_unlink=True)
    bpy.data.objects.remove(cam_o, do_unlink=True)


def far_seat_sides(bm, scale):
    """Loft the P2 arm profiles in room metres, before tripo() rotates and fits the seat."""
    uv = bm.loops.layers.uv.new("UVMap")
    # Plain swatches on the original P2 atlas. The final diffuse bake has its own
    # non-overlapping UVs, including the inside and bottom of each cup holder.
    red, pad, trim = (.423, .067), (.896, .631), (.517, .148)
    lip, well = (.493, .948), (.587, .065)

    def face(verts, swatch, smooth=False):
        f = bm.faces.new(verts if side > 0 else verts[::-1])
        f.smooth = smooth
        f.normal_update()
        axis = max(range(3), key=lambda i: abs(f.normal[i]))
        for loop in f.loops:
            p = loop.vert.co / scale
            loop[uv].uv = (swatch[0] + .012*p[(axis+1)%3], swatch[1] + .012*p[(axis+2)%3])

    def loft(levels, bands, cap, smooth_bands=(), smooth_cap=False):
        # Each outline runs from front left to front right, then around the back.
        # Shared ring vertices keep the sides closed even with back-face culling.
        rings = [[bm.verts.new((-z*scale, -side*x*scale, h*scale)) for x,z in outline]
                 for h, outline in levels]
        face(rings[0], trim)
        for band, (low, high, material) in enumerate(zip(rings[:-1], rings[1:], bands, strict=True)):
            for i in range(len(low)):
                swatch = material[i] if isinstance(material, list) else material
                face([low[i-1],high[i-1],high[i],low[i]], swatch, band in smooth_bands)
        face(rings[-1][::-1], cap, smooth_cap)

    def rect(x, w, front, back, bevel=0.):
        l, r, b = x-w, x+w, bevel
        if not b:
            return [(l,front),(r,front),(r,back),(l,back)]
        return [(l+b,front),(r-b,front),(r,front+b),(r,back-b),
                (r-b,back),(l+b,back),(l,back-b),(l,front+b)]

    def cushion(w, back):
        # Follow the rear arc of the cup, overlapping its wall but never the well.
        return [(.319+x,z) for x,z in
                [(-w,-.146),(-.043,-.132),(-.020,-.117),(.020,-.117),(.043,-.132),
                 (w,-.146),(w,back-.027),(w-.024,back),(.024-w,back),(-w,back-.027)]]

    def circle(radius):
        return [(.319+radius*math.cos(i*math.tau/14), -.178+radius*math.sin(i*math.tau/14))
                for i in range(14)]

    for side in (-1, 1):
        for bottom, top, outline in [
            (0., .028, rect(.318,.052,-.277,.009)),
            (.024, .175, rect(.312,.026,-.145,-.057)),
        ]:
            loft([(bottom,outline),(top,outline)], [trim], trim)
        loft([(.163,rect(.311,.052,-.193,.117,.014)),
              (.537,rect(.311,.059,-.206,.157,.014))],
             [[trim,trim,red,red,red,red,red,trim]], red)
        loft([(.526,cushion(.068,.174)), (.575,cushion(.068,.164)),
              (.598,cushion(.054,.146))], [trim,pad], pad, smooth_bands=(1,), smooth_cap=True)
        loft([(.513,circle(.068)), (.600,circle(.068)),
              (.600,circle(.056)), (.568,circle(.056))], [trim,lip,well], pad, smooth_bands=(0,2))


def simplify_far_seat(obj, height, budget):
    """Spend the remaining budget on the full-width P2 cushions and back shell."""
    body = bmesh.new()
    body.from_mesh(obj.data)
    bmesh.ops.remove_doubles(body, verts=body.verts, dist=1e-4)
    bmesh.ops.dissolve_degenerate(body, dist=1e-6, edges=body.edges)
    # Drop the two original arm assemblies, feet and small under-seat hardware.
    scale = height / 1.11
    unseen = set(body.verts)
    remove = []
    while unseen:
        island = [unseen.pop()]
        for vert in island:
            for edge in vert.link_edges:
                other = edge.other_vert(vert)
                if other in unseen:
                    unseen.remove(other)
                    island.append(other)
        top = max(v.co.z for v in island) / scale
        if (min(v.co.y for v in island) > -.15*scale or max(v.co.y for v in island) < .15*scale
                or top < .31):
            remove.extend(island)
        elif .8 < top < .9 and min(v.co.z for v in island) < .31*scale:
            # Inset the lower backing so its simplified facets cannot poke
            # through the full-height outer shell when viewed from behind.
            for vert in island:
                vert.co.x += .006*scale
    bmesh.ops.delete(body, geom=remove, context='VERTS')
    body.to_mesh(obj.data)
    body.free()
    obj.data.update()

    sides = bmesh.new()
    far_seat_sides(sides, scale)
    bmesh.ops.triangulate(sides, faces=[f for f in sides.faces if len(f.verts) > 4])
    if not all(edge.is_contiguous for edge in sides.edges):
        raise ValueError("Open or inconsistently wound far seat armrest")
    remaining = budget - len(sides.calc_loop_triangles())
    mod = obj.modifiers.new("FarLod", type='DECIMATE')
    mod.ratio = remaining / len(obj.data.loop_triangles)
    mod.use_collapse_triangulate = True
    mod.use_symmetry = True
    mod.symmetry_axis = 'Y'
    bpy.ops.object.modifier_apply(modifier=mod.name)
    obj.data.polygons.foreach_set("use_smooth", [True] * len(obj.data.polygons))
    sides.from_mesh(obj.data)
    sides.to_mesh(obj.data)
    sides.free()
    obj.data.update()
    if obj.data.validate(clean_customdata=False) or len(obj.data.loop_triangles) > budget:
        raise ValueError("Invalid far seat or triangle budget exceeded")


def process_asset(src_stem: str, out_name: str, decimate_tris: int, col_res: int, nrm_res: int, orm_res: int):
    glb_path = os.path.join(RAW_DIR, f"{src_stem}.glb")
    if not os.path.exists(glb_path):
        raise FileNotFoundError(f"Missing Tripo P2.0 GLB: {glb_path}")

    setup_scene()
    print(f"\n[P2 Prep] === {out_name} (src={src_stem}.glb) ===")
    bpy.ops.import_scene.gltf(filepath=glb_path)

    meshes = [o for o in bpy.context.scene.objects if o.type == 'MESH']
    if not meshes:
        raise RuntimeError(f"No meshes in {glb_path}")

    bpy.ops.object.select_all(action='DESELECT')
    for o in meshes:
        o.select_set(True)
    bpy.context.view_layer.objects.active = meshes[0]
    bpy.ops.object.parent_clear(type='CLEAR_KEEP_TRANSFORM')
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
    for o in list(bpy.context.scene.objects):
        if o.type != 'MESH':
            bpy.data.objects.remove(o, do_unlink=True)
    if len(meshes) > 1:
        bpy.ops.object.join()

    obj = bpy.context.view_layer.objects.active
    obj.name = out_name
    obj.data.name = out_name

    # Rename primary UV layer to "UVMap" consistently
    if obj.data.uv_layers:
        obj.data.uv_layers[0].name = "UVMap"
    else:
        raise RuntimeError(f"Missing UV map in {glb_path}")

    # Clean stray flat floor cord on Flos Arco lamp before computing final bounds/pivot
    if src_stem == "ph_floor_lamp":
        remove_flat_floor_wire_islands(obj)

    # Normalize pivot: center X/Y at 0.0, snap min Z to 0.0
    xs = [v.co.x for v in obj.data.vertices]
    ys = [v.co.y for v in obj.data.vertices]
    zs = [v.co.z for v in obj.data.vertices]
    cx = 0.5 * (min(xs) + max(xs))
    cy = 0.5 * (min(ys) + max(ys))
    min_z = min(zs)
    for v in obj.data.vertices:
        v.co.x -= cx
        v.co.y -= cy
        v.co.z -= min_z
    obj.data.update()
    bounds = (max(xs) - min(xs), max(ys) - min(ys), max(zs) - min(zs))

    # Extract Tripo's native PBR textures BEFORE touching materials!
    src_mat = obj.data.materials[0] if obj.data.materials else None
    if not src_mat or not src_mat.node_tree:
        raise RuntimeError(f"Missing PBR material in {glb_path}")
    bsdf = next((n for n in src_mat.node_tree.nodes if n.type == 'BSDF_PRINCIPLED'), None)
    if bsdf is None:
        raise RuntimeError(f"No Principled BSDF in {glb_path}")

    img_bc = _find_upstream_image(bsdf.inputs["Base Color"])
    img_nrm = _find_upstream_image(bsdf.inputs["Normal"])
    img_rough = _find_upstream_image(bsdf.inputs["Roughness"])
    img_metal = _find_upstream_image(bsdf.inputs["Metallic"])
    img_mr = img_rough or img_metal

    if img_bc is None or img_nrm is None or img_mr is None:
        raise RuntimeError(
            f"Incomplete Tripo PBR maps in {glb_path}: bc={img_bc}, nrm={img_nrm}, mr={img_mr}"
        )

    nrm_arr = _img_to_rgba_np(img_nrm, nrm_res)
    mr_arr = _img_to_rgba_np(img_mr, orm_res)
    print(f"[P2 Prep] Native Tripo maps: BC={img_bc.size[:]}, NRM={img_nrm.size[:]}, MR={img_mr.size[:]}")

    if out_name == "imax_seat_far":
        simplify_far_seat(obj, bounds[2], decimate_tris)
    else:
        obj.data.polygons.foreach_set("use_smooth", [True] * len(obj.data.polygons))
        obj.data.update()

    final_tris = sum(max(0, len(p.vertices) - 2) for p in obj.data.polygons)
    print(f"[P2 Prep] Final {out_name}: {final_tris:,} tris, bounds W={bounds[0]:.3f} D={bounds[1]:.3f} H={bounds[2]:.3f}")

    # Bake local contact AO directly onto Tripo's EXACT UV map (no UV regeneration!)
    ao_r = bake_local_ao_np(obj, orm_res)

    # Re-normalize normal vectors after scaling so unit length is exact
    n_vec = nrm_arr[:, :, :3] * 2.0 - 1.0
    n_len = np.linalg.norm(n_vec, axis=2, keepdims=True)
    n_vec = n_vec / np.maximum(n_len, 1e-5)
    nrm_out = np.ones((nrm_res, nrm_res, 4), dtype=np.float32)
    nrm_out[:, :, :3] = np.clip(n_vec * 0.5 + 0.5, 0.0, 1.0)

    # Pack ORM: R = Cycles Local Contact AO, G = Tripo Roughness (>=0.08), B = Tripo Metallic
    orm_out = np.ones((orm_res, orm_res, 4), dtype=np.float32)
    orm_out[:, :, 0] = ao_r
    orm_out[:, :, 1] = np.clip(mr_arr[:, :, 1], 0.08, 1.0)
    orm_out[:, :, 2] = np.clip(mr_arr[:, :, 2], 0.0, 1.0)

    bc_path = os.path.join(TEX_DIR, f"{out_name}_BaseColor.jpg")
    nrm_path = os.path.join(TEX_DIR, f"{out_name}_Normal.png")
    orm_path = os.path.join(TEX_DIR, f"{out_name}_ORM.png")
    _save_resized_srgb_jpg(img_bc, bc_path, col_res, quality=92)
    _save_linear_png(nrm_out, nrm_path)
    _save_linear_png(orm_out, orm_path)

    # Wire single clean glTF-2.0-native PBR material preserving 100% Tripo art + Local AO
    # Distant far-LOD seats omit normal map to halve fragment ALU/bandwidth across 114 distant instances!
    use_normal = (out_name != "imax_seat_far")
    clean_mat = build_single_pbr_material(out_name, bc_path, nrm_path if use_normal else None, orm_path)
    obj.data.materials.clear()
    obj.data.materials.append(clean_mat)

    # Pack images and save standalone `.blend` library for scene builders
    bpy.ops.file.pack_all()
    blend_out = os.path.join(OUT_DIR, f"{out_name}.blend")
    bpy.ops.wm.save_as_mainfile(filepath=blend_out)
    print(f"[P2 Prep] Saved library: {blend_out} ({os.path.getsize(blend_out) / (1024 * 1024):.2f} MB)")

    render_qa_views(obj, out_name, bounds)


def main():
    argv = sys.argv
    targets = argv[argv.index("--") + 1:] if "--" in argv else ["all"]
    for spec in ASSET_SPECS:
        src_stem, out_name = spec[0], spec[1]
        if "all" in targets or src_stem in targets or out_name in targets:
            process_asset(*spec)


if __name__ == "__main__":
    main()
