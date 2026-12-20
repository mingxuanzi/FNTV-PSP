"""Close the open leather panels of the P2 sofa without changing either texture atlas."""
import json
import struct
from pathlib import Path

import numpy as np

from cinema_mesh import CinemaMesh


def _open_panels(points, faces):
    # Weld only for adjacency. UV splits and the separate piping stay untouched.
    verts, remap = np.unique(points, axis=0, return_inverse=True)
    ids = remap.ravel()[faces]
    edges = np.concatenate([ids[:, [i, (i+1) % 3]] for i in range(3)])
    _, first, count = np.unique(np.sort(edges, axis=1), axis=0, return_index=True, return_counts=True)
    link = {}
    for i, j in edges[first[count == 1]]:
        x, y, z = verts[[i, j]].T
        if (np.all((-1.113 < x) & (x < -1.07)) or np.all((1.47 < x) & (x < 1.515))) and y.min() > .24:
            link[i] = j
    while link:
        ring = [next(iter(link))]
        while ring[-1] in link:
            ring.append(link.pop(ring[-1]))
        if ring[0] == ring[-1]:
            p = verts[ring[-2::-1]].astype(float)
            if np.ptp(p[:, 2]) > .10 and np.ptp(p[:, 1]) > .28:
                yield p


def _front_leather(data, vertices, faces, patch):
    # The broad rear panel is completely shadowed under the cushion. Mirror
    # the exposed triangle across the shared diagonal in BOTH texture atlases.
    xyz = vertices[faces]
    start, end = patch[[0, -1]]
    match = np.all(xyz == start, axis=2)
    row, = np.flatnonzero(match.any(1) & np.all(xyz == end, axis=2).any(1))
    tri = np.roll(faces[row], -int(match[row].argmax()))
    a, b, c = vertices[tri].astype(float)
    if not np.array_equal(b, end):
        raise ValueError("Unexpected winding at the left armrest seam")
    edge = b - a
    along = (patch - a) @ edge / (edge @ edge)
    # Keep the folded coordinates inside the lit leather, clear of the piping.
    across = -.4 * np.linalg.solve(np.stack([edge[1:], (c-a)[1:]]).T,
                                    (patch - a)[:, 1:].T)[1]
    weights = np.column_stack([1 - along - across, along, across])
    weights[[0, -1]] = np.eye(3)[:2]
    if weights.min() < -1e-6:
        raise ValueError("Armrest UV outside the adjacent leather triangle")
    out = {key: weights @ data[key][tri] for key in ("TEXCOORD_0", "TEXCOORD_1")}
    # Follow the original rounded edge, including the turn into the front seam.
    rim = [np.flatnonzero(np.all(vertices == point, axis=1))[0] for point in patch]
    rim[0], rim[-1] = tri[:2]
    normals = data["NORMAL"][rim].astype(float)
    points = [0, -2, -1]
    uv = out["TEXCOORD_0"][points]
    tangent, bitangent = np.linalg.solve(uv[1:] - uv[0], patch[points[1:]] - start)
    t = tangent - (normals @ tangent)[:, None] * normals
    t /= np.linalg.norm(t, axis=1, keepdims=True)
    out["NORMAL"] = normals
    out["TANGENT"] = np.column_stack([t, np.sign(np.cross(normals, t) @ bitangent)])
    return out


def repair_armrests(path):
    model = CinemaMesh(path)
    doc = model.doc
    node = next(n for n in doc["nodes"] if n["name"] == "PH_TripoSofa")
    prim = doc["meshes"][node["mesh"]]["primitives"][0]
    slots = {**prim["attributes"], "indices": prim["indices"]}
    data = {name: model.accessor(slot) for name, slot in slots.items()}
    vertices = data["POSITION"]
    faces = data["indices"].reshape(-1, 3)
    patches = list(_open_panels(vertices, faces))
    if not patches:
        return 0
    if sorted(map(len, patches)) != [6, 10, 10]:
        raise ValueError("Sofa changed, check the armrest openings")
    for rim in patches:
        side = 1 if rim[0, 0] < 0 else -1
        center = rim.mean(0)
        # The small front triangle needs no fan. Place the rear hub away from the piping.
        patch = rim if len(rim) == 6 else np.vstack([rim, center])
        n = len(rim)
        if n == 6:
            # The only long diagonal of the triangular opening meets the bottom
            # corner. Connect its opposite edge to the midpoint on the upright.
            lo = int(np.argmax(rim[:, 2]))
            patch = np.roll(patch, -lo, axis=0)
            local = np.array([[0, i, i+1] for i in range(1, n-1)])
        else:
            local = np.array([[i, (i+1) % n, n] for i in range(n)])
        a, b, c = patch[local].transpose(1, 0, 2)
        normals = np.cross(b-a, c-a)
        if not np.all(normals[:, 0] * side > 0):
            raise ValueError("Armrest patch folded")
        if n == 6:
            out = _front_leather(data, vertices, faces, patch)
        else:
            # Use the neighbouring broad leather panel as a donor. Translate its UVs
            # in the YZ plane instead of interpolating across unrelated atlas islands.
            xyz = vertices[faces]
            tri = faces[np.argmax(np.where(
                (xyz[:, :, 0] * side < -1).all(1) & (data["NORMAL"][faces, 0].mean(1) * side > .7),
                np.ptp(xyz[:, :, 1], axis=1) * np.ptp(xyz[:, :, 2], axis=1), 0))]
            donor = vertices[tri]
            assert np.ptp(donor[:, 2]) > .8
            normal = normals.sum(0)
            normal /= np.linalg.norm(normal)
            tangent = data["TANGENT"][tri[0]].copy()
            tangent[:3] -= normal * (tangent[:3] @ normal)
            tangent[:3] /= np.linalg.norm(tangent[:3])
            out = dict(NORMAL=np.tile(normal, (len(patch), 1)),
                       TANGENT=np.tile(tangent, (len(patch), 1)))
            yz = donor[:, 1:].astype(float)
            relative = (patch[:, 1:] - center[1:]) * [.72, 1.] + (yz.max(0) + yz.min(0)) / 2
            weights = (relative - yz[0]) @ np.linalg.inv(yz[1:] - yz[0])
            for key in ("TEXCOORD_0", "TEXCOORD_1"):
                uv = data[key][tri]
                out[key] = uv[0] + weights @ (uv[1:] - uv[0])
        out["POSITION"] = patch
        out["indices"] = (local + len(data["POSITION"])).reshape(-1, 1)
        for key, block in out.items():
            data[key] = np.vstack([data[key], block.astype(data[key].dtype)])

    # Replace just these packed views, including four-byte alignment between them.
    assert not list(_open_panels(data["POSITION"], data["indices"].reshape(-1, 3)))
    changes = {}
    for key, slot in slots.items():
        acc = doc["accessors"][slot]
        view = doc["bufferViews"][acc["bufferView"]]
        assert not acc.get("byteOffset") and "byteStride" not in view
        assert view["byteLength"] == model.accessor(slot).nbytes
        changes[acc["bufferView"]] = data[key].tobytes()
        acc["count"] = len(data[key])
    blob = bytearray()
    for i, view in enumerate(doc["bufferViews"]):
        off = view.get("byteOffset", 0)
        block = changes.get(i, model.blob[off:off + view["byteLength"]])
        view.update(byteOffset=len(blob), byteLength=len(block))
        blob.extend(block)
        blob.extend(bytes(-len(blob) % 4))
    doc["buffers"][0]["byteLength"] = len(blob)
    header = json.dumps(doc, ensure_ascii=False, separators=(",", ":")).encode()
    header += b" " * (-len(header) % 4)
    path.write_bytes(struct.pack("<4sIII4s", b"glTF", 2, 28+len(header)+len(blob), len(header), b"JSON")
                     + header + struct.pack("<I4s", len(blob), b"BIN\0") + blob)
    return len(data["indices"]) // 3 - len(faces)


if __name__ == "__main__":
    print("Armrest triangles added:", repair_armrests(Path("app/src/main/assets/environments/penthouse_cinema.glb")))

