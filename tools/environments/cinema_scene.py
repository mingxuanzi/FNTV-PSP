"""Shared Blender 5.1 authoring code for the three FNTV rooms.

Distances are metres in Stage room space. Geometry has explicit winding, including
open shells. Do not recalculate outside normals on disconnected sheets. Export
only static geometry. Movie pixels, seat instances and animated lights live in Kotlin.
"""
import hashlib
import math
import os
import subprocess
from pathlib import Path

import bmesh
import bpy
import numpy as np
from mathutils import Matrix, Vector

from cinema_mesh import optimize_draw_order, repair_tangents

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CACHE = ROOT / ".scratch" / "env_qa"
TILES = ROOT / ".scratch" / "pbr_tiles_v8"
TRIPO = ROOT / ".scratch" / "tripo_p2_clean"
ASSETS = ROOT / "app/src/main/assets/environments"
DRAWABLE = ROOT / "app/src/main/res/drawable-nodpi"
DRAFT = os.getenv("CINEMA_DRAFT") == "1"
PREVIEW = os.getenv("CINEMA_PREVIEW_ONLY") == "1"
PROBE_SIZE = 1024
WARM = (1., .53, .23)
SILK = (1., .75, .51)
DUSK = (.25, .50, 1.)


def xyz(x, y, z):
    return Vector((x, -z, y))


def link(obj):
    bpy.context.scene.collection.objects.link(obj)
    return obj


def setup(name):
    global work
    work = CACHE / (name + ("_draft" if DRAFT else "_v8"))
    work.mkdir(parents=True, exist_ok=True)
    bpy.ops.wm.read_factory_settings(use_empty=True)
    s = bpy.context.scene
    s.render.engine = "CYCLES"
    prefs = bpy.context.preferences.addons["cycles"].preferences
    for backend in ("OPTIX", "CUDA", "HIP", "METAL"):
        try:
            prefs.compute_device_type = backend
            prefs.get_devices()
            if any(d.type == backend for d in prefs.devices):
                for d in prefs.devices:
                    d.use = d.type == backend
                s.cycles.device = "GPU"
                break
        except (TypeError, RuntimeError):
            continue
    s.cycles.use_denoising = True
    s.cycles.max_bounces = 5
    s.cycles.diffuse_bounces = 3
    s.cycles.glossy_bounces = 3
    s.cycles.adaptive_threshold = .008
    s.cycles.sample_clamp_indirect = 5
    s.cycles.use_light_tree = True
    s.view_settings.view_transform = "AgX"
    s.view_settings.look = "AgX - Medium High Contrast"
    s.world = bpy.data.worlds.new("Night")
    s.world.node_tree.nodes["Background"].inputs["Strength"].default_value = 0
    s.render.resolution_percentage = 100
    s.render.image_settings.color_mode = "RGB"
    s.render.image_settings.quality = 95
    return s


def texture(path, size, data=False):
    """Cache resamples by inputs. Data textures never pass through a display transform."""
    path = Path(path)
    src = bpy.data.images.load(str(path), check_existing=True)
    src.colorspace_settings.name = "Non-Color" if data else "sRGB"
    w, h = src.size
    if max(w, h) <= size:
        return src
    out = work / f"{path.stem}_{size}{path.suffix}"
    if not out.exists() or out.stat().st_mtime < path.stat().st_mtime:
        reduced = src.copy()
        reduced.scale(round(w * size / max(w, h)), round(h * size / max(w, h)))
        reduced.filepath_raw = str(out)
        reduced.file_format = "PNG" if path.suffix == ".png" else "JPEG"
        reduced.save(quality=93)
        bpy.data.images.remove(reduced)
    img = bpy.data.images.load(str(out), check_existing=True)
    img.colorspace_settings.name = src.colorspace_settings.name
    return img


def material(name, kind):
    m = bpy.data.materials.new(name)
    m.use_backface_culling = True
    tree = m.node_tree
    tree.nodes.clear()
    out = tree.nodes.new("ShaderNodeOutputMaterial")
    shader = tree.nodes.new("ShaderNode" + kind)
    tree.links.new(shader.outputs[0], out.inputs["Surface"])
    return m, shader


def image_node(tree, img, channel="UVMap"):
    coord = tree.nodes.new("ShaderNodeUVMap")
    coord.uv_map = channel
    t = tree.nodes.new("ShaderNodeTexImage")
    t.image = img
    t.extension = "EXTEND" if channel != "UVMap" else "REPEAT"
    tree.links.new(coord.outputs[0], t.inputs["Vector"])
    return t.outputs["Color"]


def solid(name, rgb, rough=.8, metal=0.):
    m, shader = material(name, "BsdfPrincipled")
    shader.inputs["Base Color"].default_value = (*rgb, 1.)
    shader.inputs["Roughness"].default_value = rough
    shader.inputs["Metallic"].default_value = metal
    return m


def unlit(name, rgb, img=None, strength=1.):
    m, shader = material(name, "Background")
    shader.inputs["Color"].default_value = (*rgb, 1.)
    shader.inputs["Strength"].default_value = strength
    if img:
        tex = image_node(m.node_tree, img)
        tex.node.extension = "EXTEND"
        m.node_tree.links.new(tex, shader.inputs["Color"])
    return m


def connect_ao(tree, value):
    group = bpy.data.node_groups.get("glTF Material Output")
    if group is None:
        group = bpy.data.node_groups.new("glTF Material Output", "ShaderNodeTree")
        group.interface.new_socket(name="Occlusion", in_out="INPUT", socket_type="NodeSocketFloat")
    dest = next((n for n in tree.nodes if n.type == 'GROUP' and n.node_tree == group), None)
    if dest is None:
        dest = tree.nodes.new("ShaderNodeGroup")
        dest.node_tree = group
    tree.links.new(value, dest.inputs["Occlusion"])


def tile(stem, size=1024, normal=0., rough=None, metallic=0., normal_size=512):
    """UV0 always repeats in metres. The Tile marker configures the runtime sampler."""
    m = solid("M_Tile_" + stem, (.1, .1, .1), .5 if rough is None else rough, metallic)
    tree = m.node_tree
    p = tree.nodes.get("Principled BSDF")
    base = texture(TILES / (stem + "_BaseColor.jpg"), size)
    tree.links.new(image_node(tree, base), p.inputs["Base Color"])
    if rough is None:
        orm = texture(TILES / (stem + "_ORM.jpg"), 512, True)
        split = tree.nodes.new("ShaderNodeSeparateColor")
        tree.links.new(image_node(tree, orm), split.inputs["Color"])
        tree.links.new(split.outputs[1], p.inputs["Roughness"])
        tree.links.new(split.outputs[2], p.inputs["Metallic"])
        connect_ao(tree, split.outputs[0])
    if normal:
        nrm = texture(TILES / (stem + "_Normal.png"), normal_size, True)
        node = tree.nodes.new("ShaderNodeNormalMap")
        node.uv_map = "UVMap"
        node.inputs["Strength"].default_value = normal
        tree.links.new(image_node(tree, nrm), node.inputs["Color"])
        tree.links.new(node.outputs["Normal"], p.inputs["Normal"])
    return m


class Batch:
    """One indexed triangle primitive per finish. All vertices are in room space."""
    def __init__(self, name, mat, scale=1.):
        self.name, self.mat, self.scale = name, mat, scale
        self.bm = bmesh.new()
        self.uv = self.bm.loops.layers.uv.new("UVMap")

    def quad(self, corners, uv=((0.,0.), (1.,0.), (1.,1.), (0.,1.)), toward=None):
        f = self.bm.faces.new([self.bm.verts.new(xyz(*c)) for c in corners])
        for loop, value in zip(f.loops, uv):
            loop[self.uv].uv = value
        f.normal_update()
        if toward and f.normal.dot(xyz(*toward)) < 0:
            f.normal_flip()
        return f

    def grid(self, nx, ny, position, uv, toward):
        rows = []
        for j in range(ny + 1):
            rows.append([(self.bm.verts.new(xyz(*position(i / nx, j / ny))),
                          uv(i / nx, j / ny)) for i in range(nx + 1)])
        for j in range(ny):
            for i in range(nx):
                pts = (rows[j][i], rows[j][i + 1], rows[j+1][i+1], rows[j+1][i])
                f = self.bm.faces.new([p[0] for p in pts])
                for loop, (_, t) in zip(f.loops, pts):
                    loop[self.uv].uv = t
                f.normal_update()
                if f.normal.dot(xyz(*toward)) < 0:
                    f.normal_flip()

    def project(self, faces, keep=None, rotate=False, offset=0.):
        remove = []
        for f in faces:
            if not f.is_valid:
                continue
            f.normal_update()
            nx, ny, nz = f.normal
            axis = max(range(3), key=lambda k: abs(f.normal[k]))
            side = (("R" if nx > 0 else "L"), ("F" if ny > 0 else "B"),
                    ("U" if nz > 0 else "D"))[axis]
            if keep and side not in keep:
                remove.append(f)
                continue
            for loop in f.loops:
                x, y, z = loop.vert.co
                u, v = ((y, z), (x, z), (x, y))[axis]
                if rotate:
                    u, v = v, u
                loop[self.uv].uv = (u*self.scale + offset, v*self.scale)
        if remove:
            bmesh.ops.delete(self.bm, geom=remove, context="FACES")

    def box(self, lo, hi, keep=None, bevel=0., rotate=False, offset=0., segments=2):
        # Faces point Right/Left (+/-X), Up/Down (+/-Y), Back/Front (+/-Z).
        # Open faces keep their original cube winding even after triangulation.
        a, b = xyz(*lo), xyz(*hi)
        size = tuple(abs(v) for v in b-a)
        if min(size) < .00001:
            raise ValueError((self.name, lo, hi))
        mat = Matrix.Translation((a+b)*.5) @ Matrix.Diagonal((*size, 1.))
        vs = bmesh.ops.create_cube(self.bm, size=1., matrix=mat)["verts"]
        faces = {f for v in vs for f in v.link_faces}
        if bevel:
            # Feed the bevel a stable edge order across Blender invocations.
            edges = sorted({e for v in vs for e in v.link_edges},
                           key=lambda e: sorted(tuple(v.co) for v in e.verts))
            result = bmesh.ops.bevel(self.bm, geom=edges, offset=min(bevel,min(size)*.44),
                                     segments=segments, affect="EDGES", clamp_overlap=True)
            # Bevel replaces the six large quads too. Their old BMFaces are
            # invalid and the operator returns only the new strips/corners.
            # Recover the rebuilt caps via shared edges while the box is still
            # disconnected from the other objects in this material batch.
            faces = {f for bevel_face in result["faces"]
                     for edge in bevel_face.edges for f in edge.link_faces}
            if not faces:
                raise ValueError(f"{self.name}: empty bevel")
        self.project(faces, keep, rotate, offset)

    def tube(self, start, end, radius, count=12, r2=None, cap=True):
        a, b = xyz(*start), xyz(*end)
        mat = Matrix.Translation((a+b)*.5) @ (b-a).to_track_quat("Z","Y").to_matrix().to_4x4()
        vs = bmesh.ops.create_cone(self.bm, cap_ends=cap, cap_tris=False, segments=count,
                                   radius1=radius, radius2=radius if r2 is None else r2,
                                   depth=(b-a).length, matrix=mat)["verts"]
        self.project({f for v in vs for f in v.link_faces})

    def lathe(self, center, profile, count=24, axis="Y"):
        """Surface of revolution through (radius, distance) points, e.g. speaker surrounds."""
        x, y, z = center
        prev = None
        for radius, h in profile:
            ring = []
            for k in range(count):
                a = k * math.tau / count
                rx, ry = radius * math.cos(a), radius * math.sin(a)
                p = (x+rx, y+h, z-ry) if axis=="Y" else (x+rx, y+ry, z+h)
                ring.append(self.bm.verts.new(xyz(*p)))
            if prev:
                for k in range(count):
                    n = (k+1)%count
                    f = self.bm.faces.new((prev[k], prev[n], ring[n], ring[k]))
                    self.project([f])
            prev = ring

    def finish(self, split=41):
        bm = self.bm
        bm.normal_update()
        edges = [e for e in bm.edges if len(e.link_faces)==2 and e.calc_face_angle(0.) > math.radians(split)]
        if edges:
            bmesh.ops.split_edges(bm, edges=edges)
        bmesh.ops.triangulate(bm, faces=list(bm.faces))
        # Validate the source UVs before a diffuse bake can hide a bad
        # projection in a perfectly valid RoomUV atlas.
        if self.mat.name.startswith("M_Tile_"):
            for face in bm.faces:
                a, b, c = (loop[self.uv].uv for loop in face.loops)
                if abs((b-a).cross(c-a)) < 1.e-12 and face.calc_area() > 1.e-9:
                    raise ValueError(f"{self.name}: missing UVs at {face.calc_center_median()}")
        mesh = bpy.data.meshes.new(self.name)
        bm.to_mesh(mesh)
        bm.free()
        mesh.polygons.foreach_set("use_smooth", [True] * len(mesh.polygons))
        mesh.update()
        mesh.materials.append(self.mat)
        return link(bpy.data.objects.new(self.name, mesh))


def tripo(stem, name, pos, *, height=None, width=None, yaw=90):
    """Reuse native P2.0 topology and ORM. Rotate before measuring the final contact plane."""
    with bpy.data.libraries.load(str(TRIPO / (stem + ".blend")), link=False) as (contents, loaded):
        if stem not in contents.objects:
            raise ValueError(f"Re-run prepare_tripo_p2_assets.py for {stem}")
        loaded.objects = [stem]
    obj = link(loaded.objects[0])
    obj.name = obj.data.name = name
    mesh = obj.data
    # Also accept older cached P2 LODs from before the export cleanup.
    if stem == "imax_seat_far":
        mesh.validate(clean_customdata=False)
    mesh.transform(Matrix.Rotation(math.radians(yaw), 4, "Z"))
    coords = np.array([v.co[:] for v in mesh.vertices])
    low, high = coords.min(0), coords.max(0)
    size = high - low
    factor = min(height/size[2] if height else math.inf, width/size[0] if width else math.inf)
    base = Vector(((high[0]+low[0])*.5, (high[1]+low[1])*.5, low[2]))
    mesh.transform(Matrix.Translation(xyz(*pos)) @ Matrix.Scale(factor,4) @ Matrix.Translation(-base))
    obj.matrix_world = Matrix.Identity(4)
    mesh.update()
    return obj


def area(pos, target, watts, width, height=None, color=WARM, spread=160, name="Area"):
    lamp = bpy.data.lights.new(name, "AREA")
    lamp.energy = watts
    lamp.color = color
    lamp.shape = "RECTANGLE" if height else "DISK"
    lamp.size = width
    if height:
        lamp.size_y = height
    lamp.spread = math.radians(spread)
    obj = link(bpy.data.objects.new(name, lamp))
    obj.location = xyz(*pos)
    obj.rotation_euler = (xyz(*target) - obj.location).to_track_quat("-Z", "Y").to_euler()
    return obj


def camera(pos, target, fov):
    scene = bpy.context.scene
    lens = bpy.data.cameras.new("Inspection")
    obj = link(bpy.data.objects.new("Inspection", lens))
    obj.location = xyz(*pos)
    obj.rotation_euler = (xyz(*target) - obj.location).to_track_quat("-Z", "Y").to_euler()
    lens.clip_start = .025
    lens.clip_end = 140
    lens.lens = 18. / math.tan(.5 * math.radians(fov))
    scene.camera = obj
    return obj


def render(path, width, height, spp, exposure):
    scene = bpy.context.scene
    scene.cycles.samples = spp
    scene.cycles.use_denoising = True
    scene.render.resolution_x = width
    scene.render.resolution_y = height
    scene.view_settings.exposure = exposure
    scene.render.image_settings.file_format = "HDR" if path.suffix==".hdr" else "JPEG"
    scene.render.filepath = str(path)
    print("[Cinema] Render", path, flush=True)
    bpy.ops.render.render(write_still=True)


def probe(name, pos):
    """Include the room, static sources, furniture and horizon in one linear HDR probe."""
    cam = camera(pos, (pos[0], pos[1], pos[2]-1.), 90)
    cam.data.type = "PANO"
    cam.data.panorama_type = "EQUIRECTANGULAR"
    width = PROBE_SIZE
    render(work / (name+"_ibl.hdr"), width, width//2, 16 if DRAFT else 96, 0.)
    bpy.data.objects.remove(cam, do_unlink=True)


def previews(name, views, screen, strength=2., exposure=0.):
    """Render the app's own demo on a temporary screen. Never ship it in the GLB or probe."""
    film = CACHE / "dusk_still.png"
    if not film.is_file():
        film.parent.mkdir(parents=True, exist_ok=True)
        video = ROOT / "app/src/debug/assets/demo/dusk_2D.mp4"
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-ss", "9", "-i", str(video),
                        "-frames:v", "1", "-threads", "1", str(film)], check=True)
    cy, cz, w, h, r = screen
    def point(u,v):
        x = (u - .5) * w
        y = cy + (v - .5) * h
        if r:
            return (r*math.sin(x/r), y, cz + r*(1.-math.cos(x/r)))
        return (x, y, cz)
    emitter, shader = material("PreviewOnly", "Emission")
    emitter.node_tree.links.new(image_node(emitter.node_tree, texture(film, 2048)), shader.inputs["Color"])
    shader.inputs["Strength"].default_value = strength
    panel = Batch("PreviewOnly", emitter)
    panel.grid(64 if r else 1, 1, point, lambda u,v:(u,v), (0,0,1))
    screen_obj = panel.finish()
    for label, eye, target, angle in views:
        if label != "cover" and os.getenv("CINEMA_COVER_ONLY")=="1":
            continue
        cam = camera(eye, target, angle)
        width = 960 if DRAFT else 1920 if label=="cover" else 1280
        samples = 12 if DRAFT else 96 if label=="cover" else 40
        path = work / (label + ".jpg")
        render(path, width, width*9//16, samples, exposure)
        bpy.data.objects.remove(cam, do_unlink=True)
    bpy.data.objects.remove(screen_obj, do_unlink=True)


def unwrap(obj, res):
    """Pack non-overlapping UV1 islands. UV0 keeps its original real-world texel density."""
    if len(obj.data.uv_layers) != 1:
        raise ValueError("Expected a single authored UV set on " + obj.name)
    layers = obj.data.uv_layers
    layers.new(name="RoomUV")
    layers.active_index = 1
    layers[1].active_render = True
    bpy.ops.object.select_all(action="DESELECT")
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj
    bpy.ops.object.mode_set(mode="EDIT")
    bpy.ops.mesh.select_all(action="SELECT")
    bpy.ops.uv.smart_project(angle_limit=math.radians(62), island_margin=5./res,
                             margin_method="FRACTION", scale_to_bounds=True)
    bpy.ops.object.mode_set(mode="OBJECT")


def bake_pass(obj, size, ao_distance):
    """Output linear radiance for indirect + direct diffuse, or scalar local visibility."""
    scene = bpy.context.scene
    scene.render.bake.margin = 5
    scene.render.bake.margin_type = "EXTEND"
    scene.render.bake.use_selected_to_active = False
    scene.cycles.use_denoising = False
    scene.cycles.samples = (3 if DRAFT else 8) if ao_distance else (12 if DRAFT else 96)
    if not DRAFT and not ao_distance:
        scene.cycles.samples = {
            "IMAX_Clouds": 512, "IMAX_Baffles": 256, "PH_Plaster": 256,
        }.get(obj.name, 128)
    scene.cycles.use_adaptive_sampling = False
    label = obj.name + ("_RoomAO" if ao_distance else "_Diffuse")
    raw = bpy.data.images.new(label, width=size, height=size, alpha=False, float_buffer=True)
    raw.colorspace_settings.name = "Non-Color"
    old = obj.data.materials[0]
    if ao_distance:
        temp, emit = material("Contact", "Emission")
        tree = temp.node_tree
        ao = tree.nodes.new("ShaderNodeAmbientOcclusion")
        ao.inputs["Distance"].default_value = ao_distance
        ao.samples = 12 if DRAFT else 24
        tree.links.new(ao.outputs["AO"], emit.inputs["Color"])
        obj.data.materials[0] = temp
    else:
        tree = old.node_tree
    dest = tree.nodes.new("ShaderNodeTexImage")
    dest.image = raw
    tree.nodes.active = dest
    print("[Cinema] Bake", label, size, flush=True)
    if ao_distance:
        bpy.ops.object.bake(type="EMIT")
    else:
        bpy.ops.object.bake(type="DIFFUSE", pass_filter={"DIRECT","INDIRECT","COLOR"})
    pixels = np.empty(size*size*4, dtype=np.float32)
    raw.pixels.foreach_get(pixels)
    tree.nodes.remove(dest)
    if ao_distance:
        obj.data.materials[0] = old
        bpy.data.materials.remove(temp, do_unlink=True)
    bpy.data.images.remove(raw, do_unlink=True)
    return pixels.reshape((size, size, 4))


def bake_layout_key(mesh, res, dist, gain):
    """A repacked UV island must never sample a previous atlas, even in preview mode."""
    digest = hashlib.sha256(repr((DRAFT,res,dist,gain)).encode())
    for data, key, width, dtype in [
        (mesh.vertices,"co",3,np.float32), (mesh.loops,"vertex_index",1,np.int32),
        (mesh.uv_layers[0].data,"uv",2,np.float32), (mesh.uv_layers[1].data,"uv",2,np.float32),
    ]:
        values = np.empty(len(data)*width,dtype=dtype)
        data.foreach_get(key,values)
        digest.update(values)
    return digest.hexdigest()


def bake_texture(obj, res, dist, gain):
    path = work / (obj.name + ("_RoomAO.jpg" if dist else "_Diffuse.jpg"))
    key = bake_layout_key(obj.data, res, dist, gain)
    stamp = path.with_suffix(".sha256")
    if (os.getenv("CINEMA_REUSE_BAKES") != "1" or not path.exists()
            or not stamp.exists() or stamp.read_text() != key):
        rgba = bake_pass(obj, res, dist)
        rgb = rgba[:,:,:3]
        # Compact the indirect term with an edge-aware 3x3 filter before JPEG encoding.
        # Never sample across islands. Padding on the two sides exceeds the kernel width.
        rgb.clip(0., None, out=rgb)
        if dist:
            rgb[:] = .06 + .94*np.power(rgb, 1.55)
        else:
            avg = np.zeros_like(rgb)
            total = np.zeros_like(rgb[:,:,:1])
            for i in (-1,0,1):
                for j in (-1,0,1):
                    other = np.roll(rgb,(i,j),axis=(0,1))
                    w = 1. / (1. + 5.*np.abs(other-rgb).mean(axis=2,keepdims=True) /
                              (.04 + rgb.mean(axis=2,keepdims=True)))
                    avg += other*w
                    total += w
            rgb[:] = avg * gain / total
            # Preserve penumbrae and reserve headroom for dimming the baked component separately.
            rgb[:] = rgb / (1. + rgb)
            rgb[:] = np.where(rgb < .0031308, 12.92*rgb, 1.055*np.power(rgb,1./2.4)-.055)
        rgba[:,:,3] = 1.
        image = bpy.data.images.new(path.stem, width=res, height=res, alpha=False)
        image.colorspace_settings.name = "Non-Color"
        image.pixels.foreach_set(rgba.ravel())
        image.filepath_raw = str(path)
        image.file_format = "JPEG"
        image.save(quality=96)
        stamp.write_text(key)
        bpy.data.images.remove(image)
        print("[Cinema]", path.name, "median/p95/max", np.percentile(rgb,[50,95,100]), flush=True)
    return texture(path, res, bool(dist))


def folded_diffuse(obj, light):
    """Consolidate matte, distant finishes into one draw with one texture.

    The bake includes material colour, local occlusion and interreflection. Discard the
    now-unused repeat UVs. At runtime each material can still be tinted and dimmed.
    """
    layers = obj.data.uv_layers
    layers.remove(layers[0])
    layers[0].name = "UVMap"
    layers[0].active_render = True
    obj.data.materials[0] = unlit("M_Diffuse_" + obj.name, (1.,1.,1.), light)


def bake_room(surfaces, matte=()):
    """No recursive emission. Only connect the UV1 maps after all light transport is solved."""
    prepared = []
    for obj, res, dist, gain in surfaces:
        res = res if not DRAFT else max(256, res//2)
        unwrap(obj, res)
        light = bake_texture(obj, res, None, gain) if gain else None
        visibility = bake_texture(obj, min(1024,res), dist, 1.) if dist else None
        obj.data.uv_layers.active_index = 0
        obj.data.uv_layers[0].active_render = True
        prepared.append((obj,light,visibility))

    for obj, light, visibility in prepared:
        if obj.name in matte:
            folded_diffuse(obj, light)
            continue
        mat = obj.data.materials[0]
        tree = mat.node_tree
        if light:
            p = tree.nodes.get("Principled BSDF")
            tree.links.new(image_node(tree,light,"RoomUV"), p.inputs["Emission Color"])
            p.inputs["Emission Strength"].default_value = 1.
        if visibility:
            split = tree.nodes.new("ShaderNodeSeparateColor")
            tree.links.new(image_node(tree,visibility,"RoomUV"), split.inputs["Color"])
            connect_ao(tree, split.outputs[0])


def export(name, file, has_probe=True):
    """Only replace packaged resources when authoring and all bakes have succeeded."""
    from shutil import copyfile
    path = work / file
    meshes = [o for o in bpy.context.scene.objects if o.type == "MESH"]
    for obj in meshes:
        if obj.data.validate(verbose=True):
            raise ValueError("Invalid geometry on " + obj.name)
    print("[Cinema] Export", len(meshes), "meshes,", sum(len(o.data.loop_triangles) for o in meshes),
          "triangles", flush=True)
    bpy.ops.export_scene.gltf(
        filepath=str(path), export_format="GLB", export_yup=True, export_apply=True,
        export_normals=True, export_tangents=True, export_texcoords=True,
        export_vertex_color="NAME" if name == "penthouse" else "MATERIAL",
        export_vertex_color_name="CinemaTint",
        export_materials="EXPORT", export_image_format="AUTO", export_jpeg_quality=94,
        export_lights=False, export_cameras=False, export_animations=False,
    )
    if name == "penthouse":
        from sofa_repair import repair_armrests
        print("[Cinema] Repaired armrests:", repair_armrests(path), flush=True)
    print("[Cinema] Repaired tangent frames:", repair_tangents(path), flush=True)
    print("[Cinema] Reordered opaque draws:", optimize_draw_order(path), flush=True)
    print("[Cinema]", path, round(path.stat().st_size/1048576,2), "MiB", flush=True)
    if not DRAFT:
        ASSETS.mkdir(parents=True, exist_ok=True)
        if has_probe:
            copyfile(work / (name+"_ibl.hdr"), ASSETS / (name+"_ibl.hdr"))
        copyfile(path, ASSETS / file)
        DRAWABLE.mkdir(parents=True, exist_ok=True)
        target = DRAWABLE / ("env_preview_" + name + ".jpg")
        subprocess.run(["ffmpeg","-loglevel","error","-y","-i",str(work / "cover.jpg"),
                        "-vf","scale=960:540:flags=lanczos","-q:v","2",str(target)], check=True)

