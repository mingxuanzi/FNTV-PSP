"""Read local Blender GLBs and finish the tangent frames at narrow UV seams."""
from collections import Counter
import json
import struct

import numpy as np

DTYPES = {5121:"u1", 5123:"<u2", 5125:"<u4", 5126:"<f4"}
DIMS = {"SCALAR":1, "VEC2":2, "VEC3":3, "VEC4":4}


class CinemaMesh:
    """Access the two chunks exported by Blender. Vertex arrays are views of the file data."""
    def __init__(self, path):
        self.raw = bytearray(path.read_bytes())
        if struct.unpack_from("<4sII", self.raw) != (b"glTF", 2, len(self.raw)):
            raise ValueError(f"{path}: invalid GLB header")
        n, kind = struct.unpack_from("<I4s", self.raw, 12)
        if kind != b"JSON":
            raise ValueError(f"{path}: missing JSON")
        self.doc = json.loads(self.raw[20:20+n])
        size, kind = struct.unpack_from("<I4s", self.raw, 20+n)
        if kind != b"BIN\x00" or size+28+n != len(self.raw):
            raise ValueError(f"{path}: invalid binary chunk")
        self.blob = memoryview(self.raw)[28+n:]

    def accessor(self, index):
        item = self.doc["accessors"][index]
        view = self.doc["bufferViews"][item["bufferView"]]
        width = DIMS[item["type"]]
        dtype = np.dtype(DTYPES[item["componentType"]])
        offset = view.get("byteOffset",0) + item.get("byteOffset",0)
        stride = view.get("byteStride",width*dtype.itemsize)
        return np.ndarray((item["count"],width), dtype, self.blob, offset, (stride,dtype.itemsize))


def invalid_tangents(normals, tangents):
    vec = tangents[:,:3]
    length = np.linalg.norm(vec,axis=1)
    cosine = np.einsum("ij,ij->i",normals,vec)
    return ((abs(length-1.) > .0005) | (abs(cosine) > .001) |
            ~np.isfinite(vec).all(axis=1))


def repair_tangents(path):
    """Rebuild only the broken T axes. Leave MikkTSpace handedness and UV splits intact.

    Extremely thin UV islands in the leather, marble or lamp can collapse during
    tangent generation. A tangent of zero or one parallel to N gives an
    undefined basis in the headset's normal-mapped lighting.
    """
    glb = CinemaMesh(path)
    repaired = 0
    for mesh in glb.doc["meshes"]:
        for primitive in mesh["primitives"]:
            attrs = primitive["attributes"]
            if "TANGENT" not in attrs:
                continue
            normal = glb.accessor(attrs["NORMAL"])
            tangent = glb.accessor(attrs["TANGENT"])
            bad = invalid_tangents(normal, tangent)
            if not bad.any():
                continue
            # Only average gradients at the same exported vertex. Other islands
            # that meet at this position can have a different orientation.
            tris = glb.accessor(primitive["indices"]).reshape(-1,3)
            tris = tris[bad[tris].any(axis=1)]
            xyz = glb.accessor(attrs["POSITION"])[tris].astype(np.float64)
            uv = glb.accessor(attrs["TEXCOORD_0"])[tris].astype(np.float64)
            dp, dq = xyz[:,1]-xyz[:,0], xyz[:,2]-xyz[:,0]
            du, dv = uv[:,1]-uv[:,0], uv[:,2]-uv[:,0]
            sign = np.sign(du[:,0]*dv[:,1] - dv[:,0]*du[:,1])
            gradient = (dp*dv[:,1,None] - dq*du[:,1,None]) * sign[:,None]
            accum = np.zeros(normal.shape, np.float64)
            for corner in tris.T:
                np.add.at(accum,corner,gradient)
            n = normal[bad].astype(np.float64)
            n /= np.linalg.norm(n,axis=1,keepdims=True)
            vec = accum[bad]
            vec -= n * np.sum(n*vec,axis=1,keepdims=True)
            flat = np.linalg.norm(vec,axis=1) < 1.e-12
            if flat.any():
                axis = np.eye(3)[np.argmin(abs(n[flat]),axis=1)]
                vec[flat] = np.cross(axis,n[flat])
            tangent[bad,:3] = vec / np.linalg.norm(vec,axis=1,keepdims=True)
            if invalid_tangents(normal,tangent).any():
                raise ValueError(f"Check tangent frames on {mesh['name']}")
            repaired += int(bad.sum())
    if repaired:
        path.write_bytes(glb.raw)
    return repaired


def _vertex_reads(indices, size):
    """Compare draw orders with a small FIFO. Only used at export time."""
    cache = []
    reads = 0
    for vertex in indices.reshape(-1).tolist():
        if vertex not in cache:
            cache.append(vertex)
            if len(cache) > size:
                cache.pop(0)
            reads += 1
    return reads


def _order_faces(indices, vertex_count, window):
    """Walk adjacent faces, finishing low-valence vertices while still cached."""
    triangles = indices.tolist()
    adjacent = [set() for _ in range(vertex_count)]
    for index, face in enumerate(triangles):
        for v in face:
            adjacent[v].add(index)
    starts = sorted(range(len(triangles)), key=lambda i: sum(len(adjacent[v]) for v in triangles[i]))
    pending = set(starts)
    order, cache = [], []
    scores = [0] * vertex_count

    def priority(index):
        a, b, c = triangles[index]
        return scores[a] + scores[b] + scores[c], -index

    for start in starts:
        index = start
        while index in pending:
            order.append(index)
            pending.remove(index)
            for v in triangles[index]:
                adjacent[v].discard(index)
                if v not in cache:
                    cache.append(v)
            while len(cache) > window:
                scores[cache.pop(0)] = 0
            candidates = set()
            for i, v in enumerate(cache):
                if adjacent[v]:
                    # Prefer a shared edge over a single cached vertex. Break ties
                    # by remaining faces and recency, then by the original order.
                    scores[v] = 500 + min(i, 6) * 7 + 225 // len(adjacent[v])
                    candidates.update(adjacent[v])
            if not candidates:
                break
            index = max(candidates, key=priority)
    return indices[order]


def optimize_draw_order(path):
    """Group nearby opaque triangles and pack vertices in first-use order.

    Never merge vertices. UV seams, normals, tangent handedness and the ordered
    corners of every face survive. Skip glass, morph targets and buffers shared between primitives.
    This matters most for the two chair draws repeated across 130 instances.
    """
    glb = CinemaMesh(path)
    doc = glb.doc
    parts = [(mesh["name"], prim) for mesh in doc["meshes"] for prim in mesh["primitives"]]
    refs = Counter(k for _, part in parts for k in [part.get("indices"), *part["attributes"].values()])
    changed = 0
    for name, part in parts:
        material = doc["materials"][part["material"]]
        if (part.get("mode", 4) != 4 or "indices" not in part or "targets" in part or
                "Glass" in name or material.get("alphaMode", "OPAQUE") != "OPAQUE"):
            continue
        attrs = part["attributes"]
        if any(refs[k] != 1 for k in [part["indices"], *attrs.values()]):
            continue
        indices = glb.accessor(part["indices"]).reshape(-1, 3)
        if len(indices) < 50:
            continue
        count = len(glb.accessor(attrs["POSITION"]))
        # A single index order must work across different hardware cache sizes.
        candidates = [indices] + [_order_faces(indices, count, size) for size in (12, 20, 32)]
        best = min(candidates, key=lambda ids: _vertex_reads(ids, 16) + _vertex_reads(ids, 32))
        if _vertex_reads(best, 24) >= _vertex_reads(indices, 24):
            continue
        _, first_use = np.unique(best, return_index=True)
        if len(first_use) != count:
            continue
        if Counter(map(tuple, best.tolist())) != Counter(map(tuple, indices.tolist())):
            raise ValueError(f"Face winding or topology changed in {name}")
        order = first_use.argsort()
        inverse = order.argsort()
        # Verify the remap in the actual (possibly interleaved) output buffer.
        # A valid topology alone cannot catch a UV or tangent stream in old order.
        streams = {k: glb.accessor(k).copy() for k in attrs.values()}
        for accessor, original in streams.items():
            glb.accessor(accessor)[:] = original[order]
        indices[:] = inverse[best]
        if not np.array_equal(order[indices], best):
            raise ValueError(f"Index remap changed faces in {name}")
        for accessor, original in streams.items():
            if glb.accessor(accessor)[inverse].tobytes() != original.tobytes():
                raise ValueError(f"Attribute {accessor} changed in {name}")
        changed += 1
    if changed:
        path.write_bytes(glb.raw)
    return changed
