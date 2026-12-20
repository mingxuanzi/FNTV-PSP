"""
Seamless 2048x2048 Real-Time PBR Texture Set Generator (v8) for 飞牛影视 PICO Spatial.

Generates ultra-crisp, tileable real-time PBR texture sets (BaseColor JPG + OpenGL Tangent
Normal PNG + glTF Packed ORM JPG [R=AO, G=Roughness, B=Metallic]) for all architectural
floors, carpets, rugs, walls, walnut slats, marble, anodized bronze, and obsidian stone.

Because these tile seamlessly (`SamplerWrapMode.REPEAT`) at real-world scale (~1.6–2.4m
per tile), effective texel density across a 10m cinema floor reaches 10K–16K equivalent
with crisp per-pixel tangent normal micro-relief and 6-DOF real-time specular reflections!

Usage:
  blender --background --python tools/environments/generate_pbr_tiles.py
"""

import math
import os
import numpy as np
import bpy

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, "..", ".."))
TILES_DIR = os.path.join(REPO_ROOT, ".scratch", "pbr_tiles_v8")
os.makedirs(TILES_DIR, exist_ok=True)

RES = 2048


# ---------------------------------------------------------------------------
# Fast Vectorized Seamless Periodic Noise & Height-to-Normal Utilities
# ---------------------------------------------------------------------------
def _periodic_value_noise(res: int, freq_x: int, freq_y: int, seed: int) -> np.ndarray:
    """Strictly periodic 2D smoothstep value noise (100% seamless tiling across borders!)."""
    rng = np.random.default_rng(seed)
    grid = rng.random((freq_y, freq_x), dtype=np.float32)

    ys = np.linspace(0.0, freq_y, res, endpoint=False, dtype=np.float32)
    xs = np.linspace(0.0, freq_x, res, endpoint=False, dtype=np.float32)
    iy0 = np.floor(ys).astype(np.int32) % freq_y
    ix0 = np.floor(xs).astype(np.int32) % freq_x
    iy1 = (iy0 + 1) % freq_y
    ix1 = (ix0 + 1) % freq_x

    fy = ys - np.floor(ys)
    fx = xs - np.floor(xs)
    # Quintic smoothstep for zero grid artifacts
    uy = (fy * fy * fy * (fy * (fy * 6.0 - 15.0) + 10.0))[:, None]
    ux = (fx * fx * fx * (fx * (fx * 6.0 - 15.0) + 10.0))[None, :]

    v00 = grid[iy0[:, None], ix0[None, :]]
    v10 = grid[iy0[:, None], ix1[None, :]]
    v01 = grid[iy1[:, None], ix0[None, :]]
    v11 = grid[iy1[:, None], ix1[None, :]]

    top = v00 * (1.0 - ux) + v10 * ux
    bot = v01 * (1.0 - ux) + v11 * ux
    return top * (1.0 - uy) + bot * uy


def fbm_periodic(res: int, base_fx: int, base_fy: int, octaves: int = 5, persistence: float = 0.52, seed: int = 1) -> np.ndarray:
    out = np.zeros((res, res), dtype=np.float32)
    amp = 1.0
    total = 0.0
    fx, fy = base_fx, base_fy
    for o in range(octaves):
        out += amp * _periodic_value_noise(res, max(2, fx), max(2, fy), seed + o * 97)
        total += amp
        amp *= persistence
        fx = min(res // 2, fx * 2)
        fy = min(res // 2, fy * 2)
    return out / total


def height_to_normal_opengl(height: np.ndarray, strength: float = 4.0) -> np.ndarray:
    """Converts seamless 2D float heightfield [0..1] to OpenGL (+Y up) tangent-space RGB normal [0..1]."""
    # Periodic central differences (wrap around cleanly for 100% seamless tile edges!)
    h_l = np.roll(height, 1, axis=1)
    h_r = np.roll(height, -1, axis=1)
    h_d = np.roll(height, 1, axis=0)   # Blender image row 0 is bottom (V=0)
    h_u = np.roll(height, -1, axis=0)

    dx = (h_r - h_l) * strength
    dy = (h_u - h_d) * strength

    nx = -dx
    ny = -dy
    nz = np.ones_like(height, dtype=np.float32)
    inv_len = 1.0 / np.sqrt(nx * nx + ny * ny + nz * nz + 1e-12)
    nx *= inv_len
    ny *= inv_len
    nz *= inv_len

    rgb = np.stack([nx * 0.5 + 0.5, ny * 0.5 + 0.5, nz * 0.5 + 0.5], axis=-1)
    return np.clip(rgb, 0.0, 1.0).astype(np.float32)


def save_image(rgb_f32: np.ndarray, path: str, colorspace: str = 'sRGB', file_fmt: str = 'JPEG', quality: int = 94):
    h, w, _ = rgb_f32.shape
    rgba = np.ones((h, w, 4), dtype=np.float32)
    rgba[:, :, :3] = np.clip(rgb_f32, 0.0, 1.0)

    img = bpy.data.images.new(os.path.basename(path), width=w, height=h, alpha=False, float_buffer=False)
    img.colorspace_settings.name = colorspace
    img.pixels.foreach_set(rgba.ravel())

    scene = bpy.context.scene
    old_vt = scene.view_settings.view_transform
    old_look = scene.view_settings.look
    old_exp = scene.view_settings.exposure
    old_fmt = scene.render.image_settings.file_format
    old_mode = scene.render.image_settings.color_mode
    old_qual = scene.render.image_settings.quality

    # Save exact data without Filmic/AgX distortion!
    scene.view_settings.view_transform = 'Raw' if colorspace == 'Non-Color' else 'Standard'
    scene.view_settings.look = 'None'
    scene.view_settings.exposure = 0.0
    scene.render.image_settings.file_format = file_fmt
    scene.render.image_settings.color_mode = 'RGB'
    if file_fmt == 'JPEG':
        scene.render.image_settings.quality = quality
    img.save_render(path, scene=scene)

    scene.view_settings.view_transform = old_vt
    scene.view_settings.look = old_look
    scene.view_settings.exposure = old_exp
    scene.render.image_settings.file_format = old_fmt
    scene.render.image_settings.color_mode = old_mode
    scene.render.image_settings.quality = old_qual
    bpy.data.images.remove(img)


def save_pbr_set(name: str, base_rgb: np.ndarray, height: np.ndarray, normal_strength: float, ao: np.ndarray, rough: np.ndarray, metal: np.ndarray):
    nrm_full = height_to_normal_opengl(height, strength=normal_strength)
    # 2x supersampled box-downsample to crisp 1024x1024 lossless PNG tangent normals (0 JPEG blockiness, 4x leaner VRAM!)
    h, w, _ = nrm_full.shape
    nrm_v = (nrm_full * 2.0 - 1.0).reshape(h // 2, 2, w // 2, 2, 3).mean(axis=(1, 3))
    nrm_len = np.sqrt(np.sum(nrm_v * nrm_v, axis=-1, keepdims=True) + 1e-12)
    nrm_1k = np.clip((nrm_v / nrm_len) * 0.5 + 0.5, 0.0, 1.0).astype(np.float32)

    ao_b = np.broadcast_to(ao, (h, w))
    r_b = np.broadcast_to(rough, (h, w))
    m_b = np.broadcast_to(metal, (h, w))
    orm_full = np.stack([np.clip(ao_b, 0.0, 1.0), np.clip(r_b, 0.04, 0.99), np.clip(m_b, 0.0, 1.0)], axis=-1)
    orm_1k = orm_full.reshape(h // 2, 2, w // 2, 2, 3).mean(axis=(1, 3)).astype(np.float32)

    bc_path = os.path.join(TILES_DIR, f"{name}_BaseColor.jpg")
    nrm_path = os.path.join(TILES_DIR, f"{name}_Normal.png")
    orm_path = os.path.join(TILES_DIR, f"{name}_ORM.jpg")

    save_image(base_rgb, bc_path, colorspace='sRGB', file_fmt='JPEG', quality=94)
    save_image(nrm_1k, nrm_path, colorspace='Non-Color', file_fmt='PNG')
    save_image(orm_1k, orm_path, colorspace='Non-Color', file_fmt='JPEG', quality=94)
    print(f"[PBR Tiles v8] Saved {name}: BC={os.path.getsize(bc_path)//1024}KB NRM={os.path.getsize(nrm_path)//1024}KB ORM={os.path.getsize(orm_path)//1024}KB")


# ---------------------------------------------------------------------------
# 1. Smoked European Wide-Plank Oak Floor (Penthouse Hardwood — 1 tile = 2.0m x 2.0m)
# ---------------------------------------------------------------------------
def gen_smoked_oak_floor():
    res = RES
    u = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[None, :]
    v = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[:, None]

    # 8 wide planks across X (25cm each), 2 staggered plank lengths along Y (1.0m each)
    n_cols = 8
    n_rows = 2
    col_f = u * n_cols
    col_id = np.floor(col_f).astype(np.int32)
    col_frac = col_f - col_id

    # Stagger each plank column smoothly so plank end-joints never align
    offsets = np.array([0.0, 0.37, 0.71, 0.19, 0.56, 0.88, 0.29, 0.64], dtype=np.float32)
    row_f = (v * n_rows + offsets[col_id]) % n_rows
    row_id = np.floor(row_f).astype(np.int32)
    row_frac = row_f - row_id

    # Per-plank color & roughness hash so every single plank has unique natural walnut-oak tone
    plank_hash = ((col_id * 37 + row_id * 113) % 29) / 28.0
    plank_hash2 = ((col_id * 71 + row_id * 53) % 23) / 22.0

    # Crisp chamfered V-groove bevel between planks (real architectural micro-bevel!)
    bevel_x = np.minimum(col_frac, 1.0 - col_frac)
    bevel_y = np.minimum(row_frac, 1.0 - row_frac)
    groove_x = np.clip(bevel_x / 0.018, 0.0, 1.0)
    groove_y = np.clip(bevel_y / 0.008, 0.0, 1.0)
    groove = np.minimum(groove_x, groove_y)
    # Smooth S-curve bevel shoulder
    groove_smooth = groove * groove * (3.0 - 2.0 * groove)

    # Anisotropic oak wood grain stretched cleanly along Y (plank length) + wavy cathedral rings
    warp = fbm_periodic(res, 6, 4, octaves=4, seed=101)
    grain_fine = fbm_periodic(res, 64, 8, octaves=5, persistence=0.56, seed=102)
    pores = fbm_periodic(res, 180, 24, octaves=3, persistence=0.55, seed=103)
    rings = 0.5 + 0.5 * np.sin((col_frac * 2.4 + plank_hash * 5.0 + warp * 2.8) * math.pi * 2.0)
    wood_pat = 0.45 * grain_fine + 0.35 * rings + 0.20 * pores

    # Rich smoked European oak palette (in sRGB so BaseColor looks luxurious under real-time lighting!)
    c_dark = np.array([0.16, 0.11, 0.075], dtype=np.float32)
    c_mid = np.array([0.28, 0.20, 0.135], dtype=np.float32)
    c_light = np.array([0.38, 0.28, 0.195], dtype=np.float32)

    tone = np.clip(0.32 + 0.48 * wood_pat + (plank_hash - 0.5) * 0.26, 0.0, 1.0)[..., None]
    base = np.where(tone < 0.5, c_dark + (c_mid - c_dark) * (tone * 2.0), c_mid + (c_light - c_mid) * ((tone - 0.5) * 2.0))
    # Darken chamfered plank groove crevices naturally
    base = base * (0.28 + 0.72 * groove_smooth[..., None])

    # Shallow bevels retain the fine wood fibres without a bright seam under a grazing movie light.
    height = groove_smooth * .145 + grain_fine * .128 + pores * .072
    ao = 0.42 + 0.58 * groove_smooth
    # Satin-lacquered architectural oak (catches silky real-time window & movie reflections!)
    rough = .325 + .185 * (1.0 - wood_pat) + (plank_hash2 - .5) * .053 + (1.0 - groove_smooth) * .37
    metal = np.zeros((res, res), dtype=np.float32)

    save_pbr_set("smoked_oak_floor", base, height, normal_strength=3.8, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 2. Hand-Loomed Cashmere & Wool Luxury Rug (Penthouse)
# ---------------------------------------------------------------------------
def gen_cashmere_rug():
    res = RES
    u = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[None, :]
    v = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[:, None]

    # Fine tactile herringbone / woven boucle yarn structure
    freq = 96.0
    diag1 = np.sin((u * freq + v * freq) * math.pi * 2.0)
    diag2 = np.sin((u * freq - v * freq) * math.pi * 2.0)
    band = (np.floor(u * 32.0) % 2.0)
    herring = np.where(band > 0.5, diag1, diag2) * 0.5 + 0.5

    yarn_h = 0.5 + 0.5 * np.sin(v * freq * 2.0 * math.pi * 2.0)
    slub = fbm_periodic(res, 16, 16, octaves=5, persistence=0.60, seed=201)
    fuzz = fbm_periodic(res, 128, 128, octaves=3, persistence=0.60, seed=202)
    weave = 0.42 * herring + 0.26 * yarn_h + 0.18 * slub + 0.14 * fuzz

    c0 = np.array([0.23, 0.215, 0.200], dtype=np.float32)
    c1 = np.array([0.38, 0.355, 0.330], dtype=np.float32)
    base = c0 + (c1 - c0) * np.clip(weave, 0.0, 1.0)[..., None]

    height = 0.50 * herring + 0.25 * yarn_h + 0.25 * fuzz
    ao = 0.72 + 0.28 * weave
    rough = 0.88 + 0.09 * (1.0 - weave)
    metal = np.zeros((res, res), dtype=np.float32)
    save_pbr_set("cashmere_rug", base, height, normal_strength=4.5, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 3. Venetian Mineral Plaster (Penthouse Walls & Ceiling)
# ---------------------------------------------------------------------------
def gen_venetian_plaster():
    res = RES
    macro = fbm_periodic(res, 6, 6, octaves=5, persistence=0.55, seed=301)
    trowel = fbm_periodic(res, 14, 10, octaves=4, persistence=0.50, seed=302)
    micro = fbm_periodic(res, 96, 96, octaves=3, persistence=0.55, seed=303)
    pat = 0.52 * macro + 0.32 * trowel + 0.16 * micro

    c0 = np.array([0.19, 0.185, 0.182], dtype=np.float32)
    c1 = np.array([0.29, 0.282, 0.276], dtype=np.float32)
    base = c0 + (c1 - c0) * pat[..., None]

    height = 0.45 * trowel + 0.55 * micro
    ao = 0.88 + 0.12 * pat
    rough = 0.58 + 0.16 * (1.0 - macro)
    metal = np.zeros((res, res), dtype=np.float32)
    save_pbr_set("venetian_plaster", base, height, normal_strength=2.2, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 4. American Smoked Walnut Veneer (Penthouse Acoustic Slats & Credenza)
# ---------------------------------------------------------------------------
def gen_american_walnut():
    res = RES
    u = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[None, :]
    warp = fbm_periodic(res, 8, 4, octaves=4, seed=401)
    grain = fbm_periodic(res, 64, 8, octaves=5, persistence=0.55, seed=402)
    rings = 0.5 + 0.5 * np.sin((u * 10.0 + warp * 3.2) * math.pi * 2.0)
    pat = 0.50 * rings + 0.50 * grain

    c0 = np.array([0.15, 0.088, 0.052], dtype=np.float32)
    c1 = np.array([0.34, 0.205, 0.120], dtype=np.float32)
    base = c0 + (c1 - c0) * pat[..., None]

    height = 0.65 * grain + 0.35 * rings
    ao = 0.86 + 0.14 * pat
    rough = 0.24 + 0.14 * (1.0 - pat)
    metal = np.zeros((res, res), dtype=np.float32)
    save_pbr_set("american_walnut", base, height, normal_strength=3.0, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 5. Polished Nero Marquina Marble (Penthouse Bar Counter)
# ---------------------------------------------------------------------------
def gen_nero_marquina_marble():
    res = RES
    u = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[None, :]
    v = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[:, None]

    # Black limestone with a few pale calcite seams, secondary fractures and
    # crushed material at their margins. All phase slopes are integers so the
    # cracks continue across an adjacent slab without a texture seam.
    clouds = fbm_periodic(res, 4, 4, 7, .63, 501)
    grit = fbm_periodic(res, 87, 79, 4, .67, 502)
    grain = fbm_periodic(res, 324, 312, 3, .67, 503)
    warp = fbm_periodic(res, 5, 4, 8, .54, 504) - .5
    fault = fbm_periodic(res, 9, 13, 7, .56, 505) - .5
    dust = (grit - .5)*.014 + (grain - .5)*.004
    def lode(phase, width):
        d = abs(np.remainder(phase+.5, 1.) - .5)
        w = width * (.29 + 2.9 * grit**2)
        core = np.clip(1.35 - d/w, 0., 1.)
        return core + (1.-core)*.28*np.exp(-d/(w*4.5))
    seam = u + 2*v + .31*warp + .047*fault + dust + .192
    body = lode(seam, .0037) * np.clip(.52 + (clouds-.34)*2.6, .36, 1.)
    split = lode(seam+.105*fault+.016, .0018)*np.clip((.62-clouds)*4.5, 0., .67)
    branch = lode(3*u-2*v+.156*warp+.38*fault+dust+.16, .0038)
    branch *= np.clip((clouds-.325)*3.6, 0., 1.) * (.29+.42*grit)
    veins = np.clip(body+split+branch, 0., 1.)
    calcite = np.clip((grain+.6*grit-1.14)*4., 0., 1.) * (.17+.58*veins)
    mineral = np.clip(veins*(.62+.5*grain)+calcite, 0., 1.)
    matrix = (.052+.097*clouds+.038*grit+.016*grain)[..., None]
    stone = matrix*np.array([.94,.97,1.04],dtype=np.float32)
    base = stone + (np.array([.91,.885,.827],dtype=np.float32)-stone)*mineral[...,None]
    # The surface is honed across the veins. Keep the polished reflection
    # continuous and use the fine pores to break up the screen highlight.
    height = .5 + .05*grit + .03*grain - .018*mineral
    rough = .275+.101*clouds+.055*grit-.061*mineral
    save_pbr_set("nero_marquina_marble", base, height, normal_strength=1.3,
                 ao=1., rough=rough, metal=0.)


# ---------------------------------------------------------------------------
# 6. Brushed Architectural Anodized Bronze (Curtain Wall Mullions, Sconces, Trims)
# ---------------------------------------------------------------------------
def gen_anodized_bronze():
    res = RES
    brush = fbm_periodic(res, 192, 12, octaves=4, persistence=0.55, seed=601)
    macro = fbm_periodic(res, 8, 8, octaves=3, seed=602)

    c0 = np.array([0.30, 0.24, 0.18], dtype=np.float32)
    c1 = np.array([0.46, 0.37, 0.27], dtype=np.float32)
    base = c0 + (c1 - c0) * (0.65 * brush + 0.35 * macro)[..., None]

    height = brush
    ao = 0.92 + 0.08 * brush
    rough = 0.24 + 0.10 * (1.0 - brush)
    metal = np.full((res, res), 0.92, dtype=np.float32)
    save_pbr_set("anodized_bronze", base, height, normal_strength=2.2, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 7. Plush Woven Luxury Cinema Carpet (IMAX Floor & Tiered Risers)
# ---------------------------------------------------------------------------
def gen_imax_cinema_carpet():
    res = RES
    u = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[None, :]
    v = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[:, None]

    # Subtle architectural diamond-grid cinema carpet motif + dense high-freq wool pile
    d1 = np.abs(((u * 8.0 + v * 8.0) % 1.0) - 0.5) * 2.0
    d2 = np.abs(((u * 8.0 - v * 8.0) % 1.0) - 0.5) * 2.0
    diamond = np.clip(1.0 - np.minimum(d1, d2) * 3.5, 0.0, 1.0)
    pile = fbm_periodic(res, 128, 128, octaves=4, persistence=0.62, seed=701)
    macro = fbm_periodic(res, 12, 12, octaves=3, seed=702)

    c_base = np.array([0.11, 0.075, 0.088], dtype=np.float32)
    c_hi = np.array([0.19, 0.115, 0.132], dtype=np.float32)
    c_motif = np.array([0.24, 0.135, 0.145], dtype=np.float32)
    base = c_base + (c_hi - c_base) * (0.55 * pile + 0.45 * macro)[..., None]
    base = base * (1.0 - 0.32 * diamond[..., None]) + c_motif * (0.32 * diamond[..., None])

    height = 0.70 * pile + 0.30 * diamond
    ao = 0.74 + 0.26 * pile
    rough = 0.90 + 0.08 * (1.0 - pile)
    metal = np.zeros((res, res), dtype=np.float32)
    save_pbr_set("imax_cinema_carpet", base, height, normal_strength=5.0, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 8. Fluted Architectural Acoustic Wall Fabric (IMAX Side/Front/Rear Walls)
# ---------------------------------------------------------------------------
def gen_imax_acoustic_wall():
    res = RES
    u = np.linspace(0.0, 1.0, res, endpoint=False, dtype=np.float32)[None, :]

    # Deep vertical architectural acoustic ribs (24 fluted ribs per tile!) + woven cloth grain
    rib_phase = (u * 24.0) % 1.0
    # Flat-topped trapezoid fluted slat profile with deep shadow gap
    rib = np.clip(np.minimum(rib_phase / 0.14, (1.0 - rib_phase) / 0.14), 0.0, 1.0)
    rib_smooth = rib * rib * (3.0 - 2.0 * rib)
    cloth = fbm_periodic(res, 96, 96, octaves=4, persistence=0.60, seed=801)

    c_groove = np.array([0.075, 0.082, 0.100], dtype=np.float32)
    c_face = np.array([0.165, 0.178, 0.205], dtype=np.float32)
    base = c_groove + (c_face - c_groove) * rib_smooth[..., None]
    base = base * (0.86 + 0.24 * cloth[..., None])

    height = 0.82 * rib_smooth + 0.18 * cloth
    ao = 0.45 + 0.55 * rib_smooth
    rough = 0.78 + 0.14 * (1.0 - cloth)
    metal = np.zeros((res, res), dtype=np.float32)
    save_pbr_set("imax_acoustic_wall", base, height, normal_strength=7.5, ao=ao, rough=rough, metal=metal)


# ---------------------------------------------------------------------------
# 9. Honed Obsidian Satin Floor (Pure Black Void Cinema — Real-Time Movie Reflections!)
# ---------------------------------------------------------------------------
def gen_obsidian_void_floor():
    res = RES
    macro = fbm_periodic(res, 8, 8, octaves=5, persistence=0.55, seed=901)
    fine = fbm_periodic(res, 96, 96, octaves=4, persistence=0.58, seed=902)
    vein = np.power(np.clip(1.0 - np.abs(np.sin((macro * 4.0) * math.pi)), 0.0, 1.0), 10.0)

    c0 = np.array([0.048, 0.050, 0.056], dtype=np.float32)
    c1 = np.array([0.095, 0.100, 0.112], dtype=np.float32)
    base = c0 + (c1 - c0) * (0.55 * macro + 0.30 * fine + 0.15 * vein)[..., None]

    height = 0.30 * fine + 0.64 * macro + 0.06 * vein
    ao = 0.92 + 0.08 * macro
    # Spread the hot spot from punctual lights on polished stone.
    rough = 0.28 + 0.13 * (1.0 - macro) + 0.045 * fine
    metal = np.zeros((res, res), dtype=np.float32)
    save_pbr_set("obsidian_void_floor", base, height, normal_strength=2.2, ao=ao, rough=rough, metal=metal)


def gen_travertine():
    """Vein-cut, honed limestone. Distort the strata periodically across the seam."""
    t = np.arange(RES, dtype=np.float32)[:, None] / RES
    cloud = fbm_periodic(RES, 4, 8, 6, seed=928)
    bands = fbm_periodic(RES, 5, 86, 5, .58, seed=929)
    grit = fbm_periodic(RES, 310, 480, 3, .64, seed=930)
    pores = fbm_periodic(RES, 120, 360, 4, .65, seed=931)
    # Align the pores and veins with the same meandering strata.
    y = np.floor((t + .044 * (cloud - .5) + .006 * (bands - .5)) * RES).astype(np.int32)
    x = np.arange(RES)
    beds = bands[y % RES, x]
    pockets = np.clip((.32 - pores[y % RES, x] + .24 * (.5 - beds)) * 6, 0, 1)
    dark = np.clip((.32 - beds) * 3, 0, 1)
    lum = .60 + .20 * cloud + .23 * beds + .11 * grit - .40 * pockets - .16 * dark
    albedo = lum[...,None] * np.array([.79, .70, .59], dtype=np.float32)
    relief = .055 * grit + .065 * beds - .26 * pockets
    save_pbr_set("vein_cut_travertine", albedo, relief, 2.8,
                 1. - .4 * pockets, .43 + .15 * grit + .25 * pockets, 0.)


def gen_theatre_fabric():
    """Fine nap, longitudinal yarns and low-frequency pile direction changes."""
    u = np.arange(RES, dtype=np.float32)[None, :] / RES
    v = u.T
    grain = fbm_periodic(RES, 320, 460, 3, .65, seed=971)
    dye = fbm_periodic(RES, 27, 4, 5, .57, seed=979)
    nap = fbm_periodic(RES, 132, 14, 4, .52, seed=987)
    rib = np.cos(math.tau * 256 * u) * np.cos(math.tau * 320 * v)
    light = .72 + .20 * nap + .18 * grain + .18 * (dye - .5) + .055 * rib
    relief = .14 * grain + .08 * nap + .065 * rib
    for name, color in (("oxblood_velvet", (.44, .081, .115)),
                        ("linen_portiere", (.49, .45, .413))):
        base = light[..., None] * np.array(color, dtype=np.float32)
        save_pbr_set(name, base, relief, 2.2, .9 + .1 * grain, .78 + .12 * nap, 0.)


def main():
    bpy.ops.wm.read_factory_settings(use_empty=True)
    gen_smoked_oak_floor()
    gen_cashmere_rug()
    gen_venetian_plaster()
    gen_american_walnut()
    gen_nero_marquina_marble()
    gen_anodized_bronze()
    gen_imax_cinema_carpet()
    gen_imax_acoustic_wall()
    gen_obsidian_void_floor()
    gen_travertine()
    gen_theatre_fabric()
    print(f"[PBR Tiles v8] Generated all 12 seamless 2048x2048 PBR sets in {TILES_DIR}")


if __name__ == "__main__":
    main()
