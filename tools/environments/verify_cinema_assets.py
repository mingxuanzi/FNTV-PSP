"""Check the packaged cinema GLBs against the runtime layout. Requires Python 3 and NumPy.

Usage from the repository root: python tools/environments/verify_cinema_assets.py [--head-motion]
"""
import argparse
from itertools import product
import math
from pathlib import Path
import re

import numpy as np

from cinema_mesh import CinemaMesh, invalid_tangents
from pack_night_skyline import verify as verify_skyline
from imax_layout import PITCH, POSITIONS, hero_slots, riser, row_z, seat_scale_y

ROOT = Path(__file__).resolve().parents[2]
MAIN = ROOT / "app/src/main"
ENV = MAIN / "assets/environments"
MODEL = MAIN / "java/com/qiaokes/fntv/spatial/domain/model/ImmersiveEnvironment.kt"
RIG = MAIN / "java/com/qiaokes/fntv/spatial/ui/player/ImmersiveCinemaRig.kt"
# Limits include the geometry before runtime instancing. A lightmap adds no new draw.
BUDGETS = {
    "imax_theater.glb": (8, 14, 32000, 1),
    "penthouse_cinema.glb": (24, 20, 72000, 3),
    "void_cinema.glb": (2, 1, 2, 0),
}


def need(check, failure):
    if not check:
        raise ValueError(failure)


def read_glb(path):
    glb = CinemaMesh(path)
    raw, doc, accessor = glb.raw, glb.doc, glb.accessor
    mib, draws, tris, maps = BUDGETS[path.name]
    need(len(raw) <= mib * 1048576, "Asset budget exceeded")
    need(not any(doc.get(k) for k in ("animations","skins","cameras")), "Static geometry only")
    need(not set(doc.get("extensionsUsed",[]))-{"KHR_materials_unlit"}, "Unexpected glTF extension")
    need(all("bufferView" in i and i["mimeType"] in ("image/jpeg","image/png")
             for i in doc["images"]), "All images must be embedded JPEG/PNG")
    result = {}
    lightmaps = []
    diffuse = set()
    for node in doc["nodes"]:
        if "mesh" not in node:
            continue
        name = node["name"]
        need(not set(node).intersection(("matrix","rotation","translation","scale","children")),
             f"Unapplied transform on {name}")
        mesh = doc["meshes"][node["mesh"]]
        need(len(mesh["primitives"]) == 1 and name not in result, f"Duplicate draw for {name}")
        prim = mesh["primitives"][0]
        need(prim.get("mode",4)==4, "Triangle lists only")
        a = {k:accessor(v) for k,v in prim["attributes"].items()}
        need(all(np.isfinite(data).all() for data in a.values()), f"Nonfinite vertices in {name}")
        indices = accessor(prim["indices"]).reshape((-1,3))
        need(indices.max() < len(a["POSITION"]), f"Bad index in {name}")
        result[name] = a["POSITION"][indices]
        if name == "PH_TripoSofa":
            # The repaired diagonal crosses the exposed inner left arm. A closed
            # mesh still shows a black wedge if either UV atlas jumps at this edge.
            start, end = (-1.10345, .26343, .08240), (-1.11083, .62636, -.07694)
            seam = [np.linalg.norm(result[name] - p, axis=2) < .0001 for p in (start, end)]
            shared = seam[0].any(1) & seam[1].any(1)
            need(shared.sum() == 2, "Open inner left armrest")
            for corner in seam:
                pair = indices[shared][corner[shared]]
                for key in ("TEXCOORD_0", "TEXCOORD_1", "NORMAL"):
                    need(np.allclose(*a[key][pair], atol=1e-6), f"Left armrest seam in {key}")
        mat = doc["materials"][prim["material"]]
        if name in ("PH_Skyline", "PH_WindowGlass"):
            need("COLOR_0" in a and np.ptp(a["COLOR_0"][:,0])>0, f"Missing tint in {name}")
        if name == "PH_WindowGlass":
            # The mirrored ceiling and glass share a pass. Brightening the
            # former must not wash out the unlit sky in the clear aperture.
            scale = re.search(r"GLASS_REFLECTION_GAIN\s*=\s*([\d.]+)f", RIG.read_text(encoding="utf8"))
            need(scale is not None, "Missing glass gain")
            attr = doc["accessors"][prim["attributes"]["COLOR_0"]]
            need(attr.get("normalized") and attr["componentType"] == 5123, "Expected normalized pane colours")
            colours = a["COLOR_0"][:,:3] * (float(scale[1])/65535.)
            pane = a["POSITION"][:,0] > -6.
            need(np.allclose(colours[pane], [.012,.031,.075], atol=.003), "Incorrect sky tint")
            need(colours[~pane,0].max() > 1.5, "Ceiling reflections too dim")
        if name == "PH_Skyline":
            need("KHR_materials_unlit" in mat.get("extensions",{}) and
                 "baseColorTexture" in mat["pbrMetallicRoughness"], "Missing skyline fallback")
            uv = a["TEXCOORD_0"]
            need(uv.min()>=0. and uv.max()<=1. and np.all(np.ptp(uv,axis=0)>.998),
                 "Skyline does not cover the panorama")
        if mat["name"].startswith("M_Diffuse_"):
            need("KHR_materials_unlit" in mat["extensions"], f"Expected matte material on {name}")
            need("baseColorTexture" in mat["pbrMetallicRoughness"], f"Missing diffuse map for {name}")
            diffuse.add(name)
        if "normalTexture" in mat:
            need("TANGENT" in a and "NORMAL" in a, f"Missing tangent basis for {name}")
        if "TANGENT" in a:
            need(not invalid_tangents(a["NORMAL"],a["TANGENT"]).any(),f"Bad tangents in {name}")
            need(np.all(abs(a["TANGENT"][:,3])==1.),f"Bad tangent handedness in {name}")
        if "emissiveTexture" in mat:
            lightmaps.append(name)
            need(mat["emissiveTexture"].get("texCoord")==1, f"Lightmap uses wrong UVs in {name}")
            need("TEXCOORD_1" in a and a["TEXCOORD_1"].min()>=-.0001 and
                 a["TEXCOORD_1"].max()<=1.0001, f"Room UV outside the atlas on {name}")
            if "occlusionTexture" in mat:
                # The native leather ORM contains local contact AO with the Smart UVs.
                ao_set = 0 if name=="PH_TripoSofa" else 1
                need(mat["occlusionTexture"].get("texCoord",0)==ao_set,f"Wrong contact UVs on {name}")
        if "_Tile_" in mat["name"]:
            base = mat["pbrMetallicRoughness"]["baseColorTexture"]
            need(base.get("texCoord",0)==0, f"Wrong albedo UVs in {name}")
            # UV1 lighting can hide a flat UV0. Each tileable triangle must
            # still cover a patch of the albedo texture after bevel + export.
            uv = a["TEXCOORD_0"][indices].astype(float)
            area = np.abs(np.linalg.det(uv[:, 1:]-uv[:, :1]))
            xyz = result[name].astype(float)
            world = np.linalg.norm(np.cross(xyz[:,1]-xyz[:,0],xyz[:,2]-xyz[:,0]),axis=1)
            collapsed = (area <= 1e-12) & (world > 1e-9)
            need(not collapsed.any(),
                 f"{name}: {collapsed.sum()} triangles sample a line or point on UV0, "
                 f"covering {world[collapsed].sum()*.5:.4f} square metres")

    if path.name.startswith("imax"):
        need(diffuse=={"IMAX_SeatFarTemplate","IMAX_Clouds","IMAX_Baffles","IMAX_Wool"}, "Missing baked surfaces")
    if path.name.startswith("penthouse"):
        need(diffuse=={"PH_Plaster","PH_Walnut","PH_Travertine","PH_Linen","PH_Throw"},
             "Missing room surfaces")
        need(len(result["PH_TripoSofa"])==9257 and "PH_TripoSofa" in lightmaps, "Incomplete sofa")
    count = sum(len(triangles) for triangles in result.values())
    need(len(lightmaps)==maps, f"Missing static lighting in {path.name}")
    need(len(result)<=draws and count<=tris, f"Geometry budget exceeded by {path.name}")
    print(f"{path.name}: {len(raw)/1048576:.2f} MiB, {len(result)} primitives, "
          f"{count:,} tris, {len(lightmaps)} irradiance maps")
    return result


def read_layout(filename):
    code = MODEL.read_text(encoding="utf-8")
    start = code.index(f'glbAssetPath = "environments/{filename}"')
    body = code[start:code.index("defaultSeatId",start)]
    def scalar(text, key):
        value = re.search(rf"\b{key}\s*=\s*(-?[\d.]+)f",text)
        need(value is not None, f"Missing {key} in {filename}")
        return float(value[1])
    screen = [scalar(body,key) for key in ("centerX","centerY","centerZ","maxWidth","maxHeight","curveRadius")]
    eyes, yaws = {}, {}
    for seat in re.findall(r"ImmersiveSeat\((.*?)\)",body,re.S):
        key = re.search(r'id = "(.+?)"',seat)[1]
        eyes[key] = [scalar(seat,"eye"+axis) for axis in "XYZ"]
        yaws[key] = math.radians(scalar(seat,"rootYawDegrees"))
    need(len(eyes)==4, "Expected four accessible seats per cinema")
    return screen, eyes, yaws


def expand_auditorium(geometry, eye):
    hero = geometry.pop("IMAX_SeatHeroTemplate")
    far = geometry.pop("IMAX_SeatFarTemplate")
    need(len(hero)>9500 and len(far)<=750, "Seat tiers changed")
    for tile in (hero,far):
        need(abs(tile[:,:,1].min()) < 1e-4, "Floating seat")
        need(np.ptp(tile[:,:,0]) < .9 and np.ptp(tile[:,:,1]) < 1.111, "Seat exceeds deck")
    near = hero_slots(eye)
    for r, col in POSITIONS:
        template = hero if (r,col) in near else far
        scale = seat_scale_y(r, col, eye)
        placed = template * np.array([1.,scale,1.],np.float32) + np.array(
            [col*PITCH, riser(r), row_z(r)],np.float32)
        if scale != 1.:
            need(eye[1] - placed[:,:,1].max() > .35, "Occupied headrest too close")
        geometry[f"row{r}_seat{col}"] = placed


def eye_positions(center, yaw, head_motion):
    """Invert room yaw for a 68 mm IPD and the corners of a seated movement envelope."""
    right = np.array([math.cos(yaw),0.,math.sin(yaw)])
    up = np.array([0.,1.,0.])
    forward = np.cross(up,right)
    origins = [np.array(center)]
    if head_motion:
        motions = product((-.12,.12),(-.095,.10),(-.12,.08))
        origins.extend(center + x*right + y*up + z*forward for x,y,z in motions)
    for origin in origins:
        for offset in (-.034,.034):
            yield origin+offset*right


def window_eyes(center, yaw, head_motion):
    yield from eye_positions(center, yaw, head_motion)
    if not head_motion:
        return
    # Facing the glass rotates the eye separation away from the screen's
    # horizontal axis. Also look diagonally at the jambs, leaning in the chair.
    for angle in (45, 90, 135):
        a = math.radians(angle)
        right = np.array([math.cos(a), 0., -math.sin(a)])
        for eye, height, reach in product((-.034,.034), (-.18,.24), (-.23,.23)):
            yield center + eye*right + np.array([reach, height, 0.])


def front_face_ray_test(surface, targets, require_background=False):
    """Return targets missing a front face before them (or beyond them for the skyline)."""
    a = surface[:,0]
    b,c = surface[:,1]-a,surface[:,2]-a
    n = np.cross(b,c)
    def uncovered(eye):
        direction = targets-eye
        d = eye-a
        denom = np.einsum("ij,kj->ik",direction,n)
        u = np.einsum("ij,kj->ik",direction,np.cross(d,c))
        v = np.einsum("ij,kj->ik",direction,np.cross(b,d))
        dist = np.sum(d*n,axis=1)
        # For a front face, t = -dist/denom. Each target is at t=1.
        depth = dist > -denom if require_background else (dist>0.) & (dist < -denom)
        hits = ((denom < 0.) & depth & (u <= 1.e-7) &
                (v <= 1.e-7) & (u+v >= denom-1.e-7))
        return targets[~hits.any(axis=1)]
    return uncovered


def check_far_armrests(far):
    """Test the visible geometry after export, including culling and depth of the wells."""
    angles = np.arange(48) * (math.tau / 48)
    circle = np.column_stack((np.cos(angles), np.zeros_like(angles), np.sin(angles)))
    for side in (-1, 1):
        x = side * .319
        above = np.array([x, 2., -.178])
        rim = [x, .585, -.178] + .060*circle
        well = [x, .550, -.178] + np.vstack((.040*circle, .020*circle, np.zeros(3)))
        need(len(front_face_ray_test(far, rim)(above)) == 0, "Broken far seat cup rim")
        need(len(front_face_ray_test(far, well)(above)) == 0, "Open far seat cup bottom")
        need(len(front_face_ray_test(far, well + [0.,.030,0.])(above)) == len(well),
             "Collapsed far seat cup recess")
        pads = np.array(list(product(x + np.linspace(-.04,.04,5), [.58], np.linspace(-.08,.10,10))))
        need(len(front_face_ray_test(far, pads)(above)) == 0, "Broken far seat arm pad")
        panel = np.array(list(product([x], np.linspace(.19,.51,9), np.linspace(-.16,.09,9))))
        gaps = front_face_ray_test(far, panel)(np.array([side, .35, 0.]))
        need(len(gaps) == 0, "Open far seat arm support")


def sightlines(geometry, screen, eyes, yaws, head_motion):
    """Cast both eyes to the centre, perimeter and interior of the actual video mesh."""
    x,y,z,w,h,r = screen
    points = []
    for i in np.linspace(-.5,.5,9):
        dx = i*w if not r else r*math.sin(i*w/r)
        dz = 0 if not r else r*(1.-math.cos(i*w/r))
        for j in np.linspace(-.5,.5,7):
            points.append((x+dx,y+j*h,z+dz))
    ends = np.cumsum([len(t) for t in geometry.values()])
    names = list(geometry)
    triangles = np.concatenate(list(geometry.values())).astype(np.float64)
    starts = triangles[:,0]
    u = triangles[:,1]-starts
    v = triangles[:,2]-starts
    normals = np.cross(u,v)
    low,high = triangles.min(axis=1),triangles.max(axis=1)

    rays = 0
    for seat, center in eyes.items():
        for eye in eye_positions(center, yaws[seat], head_motion):
            rays += len(points)
            # Discard triangles outside the union of all sightlines and precompute edge planes.
            near = np.minimum(np.min(points,axis=0),eye)
            far = np.maximum(np.max(points,axis=0),eye)
            ok = np.flatnonzero(np.all((high>=near)&(low<=far),axis=1))
            delta = eye-starts[ok]
            normal = normals[ok]
            distance = np.sum(delta*normal,axis=1)
            pu,pv = np.cross(delta,v[ok]),np.cross(u[ok],delta)
            for point in points:
                ray = point-eye
                dot = lambda a: a[:,0]*ray[0]+a[:,1]*ray[1]+a[:,2]*ray[2]
                # Barycentric coordinates of the intersection, with t in (0,1).
                denom = dot(normal)
                valid = (abs(denom)>1.e-10) & (-distance*denom>0)
                inv = np.divide(1.,denom,out=np.zeros_like(denom),where=valid)
                t = -distance*inv
                a,b = dot(pu)*inv, dot(pv)*inv
                hits = valid & (t<.99995) & (a>=0.) & (b>=0.) & (a+b<=1.)
                if hits.any():
                    idx = np.flatnonzero(hits)[0]
                    blocker = names[np.searchsorted(ends,ok[idx],side="right")]
                    raise ValueError(f"{seat} blocked by {blocker} at {eye+t[idx]*ray}, target {point}")
    print(f"  unobstructed: {rays} rays, {', '.join(eyes)}")


def window_checks(geometry, eyes, yaws, head_motion):
    """Check the exported window, independently of the Blender profile generator."""
    x, sill, head = -4.354, .103, 3.194
    front, back = -5.20, 5.40
    centers = np.linspace(front+.047, back-.047, 7)
    widths = np.array([.079]+[.04]*5+[.079])
    glazing = geometry["PH_WindowGlass"].astype(float)
    # Mirrored ceiling lights are in the same draw, well beyond the actual glass.
    panes = glazing[glazing[:,:,0].min(axis=1) > -6.]
    need(len(panes)==12 and np.allclose(panes[:,:,0], x, atol=.0001, rtol=0),
         "Six panes must share the glazing pocket")
    need((glazing[:,:,0].max(axis=1) < -12.).sum() >= 10, "Missing glass reflections")

    def solid_at(name, points):
        # Every sampled point inside the extrusions must see a front and a
        # back face on opposite sides along X. This detects an open profile
        # or a strip that only lines up in a straight-on projection.
        surface = geometry[name].astype(float)
        surface = surface[surface[:,:,0].max(axis=1) < -4.15]
        a = surface[:,0]
        b, c = surface[:,1]-a, surface[:,2]-a
        normal = np.cross(b,c)[:,0]
        valid = np.abs(normal) > 1.e-10
        a,b,c,normal = a[valid],b[valid],c[valid],normal[valid]
        for batch in np.array_split(np.asarray(points), (len(points)+255)//256):
            dy,dz = batch[:,1,None]-a[:,1],batch[:,2,None]-a[:,2]
            u = (dy*c[:,2]-dz*c[:,1])/normal
            v = (dz*b[:,1]-dy*b[:,2])/normal
            inside = (u>=-1.e-7)&(v>=-1.e-7)&(u+v<=1.0000001)
            depth = a[:,0] + u*b[:,0] + v*c[:,0] - batch[:,0,None]
            for sign in (1.,-1.):
                closed = np.any(inside & (sign*depth>.0001) & (sign*normal>0.), axis=1)
                if not closed.all():
                    raise ValueError(f"Open window profile {name} at {batch[~closed][0]}")

    rail, seal = [], []
    for i in range(6):
        left, right = centers[i]+widths[i], centers[i+1]-widths[i+1]
        bay = panes[(panes[:,:,2].mean(axis=1)>left)&(panes[:,:,2].mean(axis=1)<right)]
        need(len(bay)==2, f"Missing glass in bay {i+1}")
        vertices = np.unique(bay.reshape(-1,3),axis=0)
        edges = [[x,y,z] for y in (sill-.018,head+.018) for z in (left-.018,right+.018)]
        need(len(vertices)==4 and np.allclose(vertices,edges,atol=.0001,rtol=0),
             f"Pane {i+1} must engage all four rails by 18 mm")
        triangles = np.cross(bay[:,1]-bay[:,0],bay[:,2]-bay[:,0])
        area = (right-left+.036)*(head-sill+.036)
        need(np.allclose(triangles[:,0],area,rtol=.0001), f"Incomplete pane {i+1}")
        for z, sign in ((left,1.), (right,-1.)):
            for y in np.linspace(sill,head,65):
                seal.append((x,y,z+sign*.010))
                rail.append((x,y,z-sign*.017))
        for y, sign in ((sill,1.),(head,-1.)):
            for z in np.linspace(left,right,41):
                seal.append((x,y+sign*.010,z))
                rail.append((x,y-sign*.017,z))
    # Extend into the front and rear walls and through floor/soffit.
    rail.extend((x,y,z) for y in np.linspace(.095,3.21,105) for z in (front-.01,back+.01))
    rail.extend((x,y,z) for y in (-.01,3.32) for z in np.linspace(front,back,321))
    solid_at("PH_BrushedMetal",rail)
    solid_at("PH_Graphite",seal)

    # Every ray through the window opening must reach a front-facing sky
    # triangle, including both eyes from the window lounge at maximum lean.
    sky = geometry["PH_Skyline"].astype(float)
    targets = np.array([(x,y,z) for y in np.linspace(sill,head,7)
                        for z in np.linspace(front,back,25)])
    outside = front_face_ray_test(sky, targets, True)
    # Cast from the seats to the seals around all four edges of each pane,
    # and to the rail ends that used to leave a visible gap at the corners.
    metal = np.concatenate((geometry["PH_BrushedMetal"], geometry["PH_Graphite"])).astype(float)
    metal = metal[(metal[:,:,0].max(axis=1)<-4.15) & (metal[:,:,0].min(axis=1)>-4.5)]
    seams = np.array(seal[::8] + [(x,y,z) for z in centers for y in
        (sill-.009,sill+.001,head-.001,head+.009)])
    open_seam = front_face_ray_test(metal, seams)
    total = total_seams = 0
    for seat,center in eyes.items():
        for eye in window_eyes(center,yaws[seat],head_motion):
            for check,part in ((outside,"skyline"),(open_seam,"seal")):
                gaps = check(eye)
                if len(gaps):
                    raise ValueError(f"{seat}: uncovered {part} at {gaps[0]} viewed from {eye}")
            total += len(targets)
            total_seams += len(seams)
    print(f"  6 panes, 18 mm engagement, {len(rail)+len(seal)} profile checks, "
          f"{total} skyline rays, {total_seams} seal rays")


def check(head_motion=False):
    for file in BUDGETS:
        geometry = read_glb(ENV/file)
        screen, eyes, yaws = read_layout(file)
        if file.startswith("penthouse"):
            verify_skyline(ENV/"victoria_peak.ktx")
            window_checks(geometry,eyes,yaws,head_motion)
            need(sum(k.startswith("PH_Tripo") for k in geometry)==5, "Missing P2 furniture")
            for obj in ("PH_TripoSofa","PH_TripoCoffeeTable","PH_TripoLoungeChair",
                        "PH_TripoFloorLamp","PH_TripoOliveTree"):
                plane = .02 if obj in ("PH_TripoSofa","PH_TripoCoffeeTable") else 0.
                need(abs(geometry[obj][:,:,1].min()-plane)<.001, f"{obj} not grounded")
        for name, tri in geometry.items():
            if name.endswith("Aperture") or name=="PH_WindowGlass" or name=="Void_Obsidian":
                axis = 0 if "Glass" in name else 1 if "Obsidian" in name else 2
                normals = np.cross(tri[:,1]-tri[:,0],tri[:,2]-tri[:,0])
                visible = normals[:,axis]
                need(visible.max()>0 and visible.min()>=-1e-5, f"Incorrect winding on {name}")
        if file.startswith("imax"):
            check_far_armrests(geometry["IMAX_SeatFarTemplate"])
            for seat,eye in eyes.items():
                active = geometry.copy()
                expand_auditorium(active, eye)
                need(len(active)==len(geometry)-2+130, "IMAX count mismatch")
                sightlines(active, screen, {seat:eye}, yaws, head_motion)
        else:
            sightlines(geometry, screen, eyes, yaws, head_motion)
    for name in ("imax","penthouse"):
        data = (ENV/f"{name}_ibl.hdr").read_bytes()
        need(b"-Y 512 +X 1024" in data[:1024], f"{name}: wrong HDR dimensions")
    print("Cinema asset checks passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--head-motion", action="store_true",
                        help="Check eight seated offsets in addition to the neutral eye position")
    check(parser.parse_args().head_motion)
