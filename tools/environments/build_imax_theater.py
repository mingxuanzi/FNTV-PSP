"""Curved auditorium, 130 seats and a recessed projection booth. Blender 5.1, metres."""
import math
import sys
from pathlib import Path

import bpy
from bpy_extras.mesh_utils import mesh_linked_uv_islands

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import cinema_scene as c
from imax_layout import PITCH, ROW_PITCH, POSITIONS, hero_slots, riser, row_z, seat_scale_y

HALF_W, FRONT, BACK, HEIGHT = 10.2, -11.35, 10.65, 12.2
SCREEN = (5.50, -10.60, 15.60, 8.78, 24.)


def plain_headrest(mesh):
    """Map both front panels to the same strip of plain fabric on the P2 atlas.

    Use a shared projection across the sewn edge to avoid a colour seam. This
    keeps the material maps registered without editing the source images.
    """
    uv = mesh.uv_layers[0].data
    panels = []
    for island in mesh_linked_uv_islands(mesh):
        loops = [i for face in island for i in mesh.polygons[face].loop_indices]
        verts = [mesh.vertices[mesh.loops[i].vertex_index].co for i in loops]
        if min(v.z for v in verts) > .85 and max(v.z for v in verts) > 1.10:
            panels.append(loops)
    if len(panels) != 2:
        raise ValueError(f"Check the headrest UV panels on {mesh.name}")
    for panel in panels:
        for i in panel:
            x, y, z = mesh.vertices[mesh.loops[i].vertex_index].co
            uv[i].uv = (.381 + .083*x + .028*(y+.23), .663 + .236*(z-.985) + .035*(y+.23))
    mesh.update()


def seats():
    hero, far = [c.tripo("imax_seat_" + tier.lower(), "IMAX_Seat"+tier+"Template",
                        (0.,0.,0.), height=1.11, width=.85) for tier in ("Hero","Far")]
    for obj in (hero, far):
        plain_headrest(obj.data)
        obj.hide_render = True
    copies = []
    # The cover and light probe see the rear view. Seat centres and rake are common
    # to all four layouts. Only the 16 closest meshes change on a seat teleport.
    eye = (0.,6.60,8.14)
    near = hero_slots(eye)
    for row, col in POSITIONS:
        src = hero if (row,col) in near else far
        copy = c.link(bpy.data.objects.new(f"Seat_{row}_{col}", src.data))
        copy.location = c.xyz(PITCH*col, riser(row), row_z(row))
        copy.scale.z = seat_scale_y(row, col, eye)
        copies.append(copy)
    return (hero, far), copies


def screen_arc(batch, width, y0, y1, setback, n=48):
    def point(u,v):
        a = (u-.5) * width / 24
        return (24*math.sin(a), y0+(y1-y0)*v, 13.4-24*math.cos(a)+setback)
    batch.grid(n, 1, point, lambda u,v:(width*u/2, (y1-y0)*v/2), (0,0,1))


def stage(carpet, wall, velvet, trim, shadow, leds):
    # Curvature matches CurvedScreenMeshFactory. The absorbing border also masks letterboxing.
    mask = c.Batch("IMAX_Aperture", c.unlit("M_OpticalBlack", (.0007,.0006,.0007)))
    screen_arc(mask, 16.02, .92, 10.08, -.055)
    mask.finish()
    for y in (.905, 10.078):
        screen_arc(trim, 16.10, y, y+.032, -.042)
    for sign in (-1,1):
        trim.box((sign*7.858,.905,-9.38), (sign*7.895,10.11,-9.31), bevel=.008)
        # Small radial folds gather at the pelmet, opening into the scalloped hem below.
        def point(u,v):
            a = u*math.tau*7
            span = 7.92 + 1.96*u + .025*math.sin(a)*v
            lobe = (.153-.04*v)*math.cos(a+.15*math.sin(6*u)*v) + .032*math.sin(2*a)
            depth = -9.40 + .33*u - .38*v + lobe
            return sign*span, .04+v*10.66+.022*(1-v)*math.sin(a), depth
        velvet.grid(96, 8, point, lambda u,v:(u*2.2,v*5.5), (0,0,1))
        wall.box((sign*9.95,.0,-11.35), (sign*10.20,11.91,-9.52), keep="LRB")
        # Floor uplights graze the curtains from below. No live cone or shadow map.
        for k in range(3):
            x = sign*(8.15+k*.68)
            c.area((x,.16,-8.50), (x,5.4,-9.55), 110, .31, spread=61)
            c.area((x,10.08,-8.81),(x,5.55,-9.70), 46, .39, spread=60)
            shadow.tube((x,.012,-8.5), (x,.055,-8.50), .125, 16)
            leds.tube((x,.056,-8.50), (x,.058,-8.50), .074,16)
    # Deep upholstered valance and a softly curved three-level stage.
    wall.box((-10.2,10.18,-11.35), (10.2,12.2,-8.62),keep="BD")
    wall.box((-10.2,0.,-11.35), (10.2,10.19,-10.91), keep="B")
    for i in range(3):
        y = .16*(i+1)
        w = 7.98-.21*i
        front = lambda u: -6.83 - .23*i - .91*(2*u-1)**2
        carpet.grid(48,1,lambda u,v:((2*u-1)*w,y,front(u)*(1-v)-11.2*v),
                    lambda u,v:(u*w, (front(u)*(1-v)-11.2*v)*.5), (0,1,0))
        carpet.grid(48,1,lambda u,v:((2*u-1)*w,y-.16+.16*v,front(u)),
                    lambda u,v:(u*w, .08*v), (0,0,1))
        trim.grid(48,1,lambda u,v:((2*u-1)*w,y-.045+.022*v,front(u)+.003),
                  lambda u,v:(u*w, .01*v), (0,0,1))
        for s in (-1,1):
            carpet.box((s*(w-.016),y-.16,-11.20),(s*w,y,front(1)),keep="RL")
    # Baffle return hides the space below and above the curved backing at a raking angle.
    for low,high in ((.47,.915),(10.078,10.34)):
        screen_arc(wall,16.14,low,high,-.065)
    screen_arc(leds,15.45,.556,.571,-.038)
    for x in (-6,-3,0,3,6):
        c.area((x,.91,-9.12), (x,.42,-8.42), 9, 2.8, .035, spread=96)
    c.area((0.,9.4,-8.64), (0.,.22,-8.4), 350., 14., .28, (.6,.72,1.), spread=64)


def auditorium(carpet, trim, black, leds):
    carpet.box((-HALF_W,-.2,FRONT), (HALF_W,0.,row_z(0)-ROW_PITCH*1.5), keep="U")
    deck = 6.31
    for row in range(10):
        y = riser(row)
        prev = riser(row-1) if row else 0.
        z = row_z(row) - ROW_PITCH*.5
        end = z+ROW_PITCH if row<9 else BACK
        # On each side the aisle transitions to the current deck *before* its leading edge.
        carpet.box((-deck,prev,z),(deck,y,end),keep="UF")
        count = max(2, math.ceil((y-prev)/.18))
        step = ROW_PITCH/count
        if row == 0:
            carpet.box((-deck,-.1,z-ROW_PITCH),(deck,0.,z), keep="U")
        for s in (-1,1):
            for k in range(count):
                z0 = z-ROW_PITCH+k*step
                top = prev+(k+1)*(y-prev)/count
                base = prev+k*(y-prev)/count
                carpet.box((s*deck,prev,z0), (s*HALF_W,top,z0+step), keep="ULR")
                carpet.box((s*deck,base,z0), (s*HALF_W,top,z0+.01), keep="F")
                # Anodised anti-slip nosings with dual flush strips, visible from the upper decks.
                black.box((s*deck,top-.025,z0-.009),(s*8.30,top+.002,z0+.081),keep="UFB")
                for x0 in (6.41,7.93):
                    leds.box((s*x0,top-.01,z0-.011),(s*(x0+.285),top+.005,z0+.042),keep="UF")
                if k == count-1:
                    leds.box((s*6.40,top+.002,z0+.055),(s*8.22,top+.004,z0+.072),keep="U")
            # Stanchions and uninterrupted handrails follow the rake. Feet sit in the last tread.
            rail0 = (s*8.50,prev+.86,z-ROW_PITCH)
            rail1 = (s*8.50,y+.86,z)
            trim.tube(rail0, rail1, .034, 10)
            trim.tube((s*8.50, y-.012, z-.02),rail1,.025,8)
            trim.tube((s*8.50, y-.005,z-.02),(s*8.50, y+.019,z-.02),.084,10)
            if row==9:
                carpet.box((s*deck,y-.15,z),(s*HALF_W,y,BACK),keep="U")
            if row==0:
                trim.tube((s*8.50, 0., z-ROW_PITCH), rail0,.025,8)
            # Low recessed aisle lighting behind the side rail.
            c.area((s*8.98,y+.62,z-.31),(s*7.1,y-.03,z-.52), 6., .16, color=c.WARM, spread=97)



def exit_portal(s, z, floor, wall, trim, black, exit_sign):
    # Doors are inset into the inner reveal, with the face toward the auditorium.
    side = "L" if s == 1 else "R"
    def slab(batch, x, ya, yb, za, zb, deep=.05):
        batch.box((s*x,floor+ya,z+za), (s*(x+deep),floor+yb,z+zb),keep=side+"UFB")
    slab(black, 9.70, .01, 2.37, -1.03,1.03,.35)
    for j in (-1,1):
        slab(wall, 9.65, .025, 2.325, j*.014, j*.99)
        slab(trim, 9.59, .86,.91,j*.12,j*.88,.07)
        slab(trim, 9.633,0.,2.38,j*1.013,j*1.046,.1)
    slab(trim, 9.634,2.35,2.41,-1.04,1.04)
    slab(black, 9.64,2.49,2.83,-.41,.41,.47)
    # Low green wayfinding panels, arrow and door pictogram.
    slab(exit_sign, 9.624,2.644,2.679,-.23,.07,.021)
    for j in (-1,1):
        exit_sign.tube((s*9.614, floor+2.663, z-.24),
                       (s*9.614, floor+2.664+j*.087,z-.14), .018,6)
    for x in (.126,.294):
        slab(exit_sign, 9.622,2.559,2.77,x,x+.022)
    slab(exit_sign, 9.621,2.755,2.782,.126,.316)
    slab(exit_sign, 9.624,2.59,2.732,.174,.247)
    c.area((s*9.18,floor+3.22,z), (s*9.71,floor+.4,z), 32,.45, .23, c.SILK, 88)


def side_walls(wall, trim, black, leds):
    exit_sign = c.Batch("IMAX_Wayfinding",c.unlit("M_Safety",(.045,.58,.34)))
    for s in (-1,1):
        side = "L" if s == 1 else "R"
        wall.box((s*HALF_W,0.,FRONT), (s*(HALF_W+.13),HEIGHT,BACK),keep=side)
        for k in range(8):
            center = -8.40 + k*2.52
            front, back = center-1.237, center+1.237
            # Shallow angled fins with a shadow gap between acoustic bays.
            def position(u,v):
                return s*(10.10-.24*u), .02+v*11.56, front+(back-front)*u
            wall.grid(1,1,position,lambda u,v:(1.25*u,5.78*v),(-s,0,0))
            wall.box((s*9.86,.02,back),(s*10.19,11.58,back+.022),keep="BF")
            trim.box((s*9.848,.03,back-.040),(s*9.88,11.55,back-.012),keep=side+"FB")
            if k in (0,7):
                bottom = 0. if k==0 else riser(9)
                exit_portal(s, center+(.53 if k==0 else .20), bottom, wall, trim, black, exit_sign)
                continue
            t = (k-1)/5
            y = 3.23 + 4.20*t
            # Bronze-sided, opal core, louvered up/down fixture casts two wall washers.
            black.box((s*9.70,y-.86,center-.19),(s*10.01,y+.86,center+.19),keep=side+"UDFB")
            for d in (-1,1):
                trim.box((s*9.635,y-.80,center+d*.117),
                         (s*9.802,y+.80,center+d*.169),bevel=.012,segments=1)
                trim.box((s*9.675,y+d*.838,center-.167),
                         (s*9.79,y+d*.90,center+.167),keep=side+"UDFB")
                c.area((s*9.776,y+d*.922,center),(s*10.02,y+d*2.4,center),
                       74 if d==1 else 46, .305, color=(1.,.496,.175), spread=74)
            leds.box((s*9.684,y-.79,center-.108),(s*9.715,y+.79,center+.108),keep=side+"FB")
            for d in (-.64,.64):
                trim.box((s*9.66,y+d-.017,center-.12),(s*9.696,y+d+.017,center+.12),keep=side+"UD")
            # Perforated surround speakers and cabinet below the ceiling.
            box_y = 8.16 + t*1.4
            black.box((s*9.442,box_y,center-.32), (s*10.025,box_y+.85,center+.32),bevel=.04,segments=1)
            wall.box((s*9.43,box_y+.03,center-.28), (s*9.447,box_y+.82,center+.28),keep=side)
            trim.box((s*9.421,box_y+.082,center-.055),(s*9.432,box_y+.113,center+.055),keep=side)
    exit_sign.finish()


def overhead(wall, ceiling, trim, black, leds):
    ceiling.box((-10.21,12.17,FRONT), (10.21,12.28,BACK), keep="D")
    for s in (-1,1):
        wall.box((s*9.27,11.22,-9.79),(s*10.24,12.23,BACK),keep="LRD")
        trim.box((s*9.245,11.245,-9.79),(s*9.307,11.295,BACK),keep="LRD")
        leds.box((s*9.228,11.50,-9.79),(s*9.25,11.548,BACK),keep="LRD")
        c.area((s*9.08,11.4,.42),(s*9.64,9.51,.42), 735, .13,19.74, (.35,.46,1.),112)
    # Floating ceiling clouds with recessed perimeters and pairs of downlights.
    for k in range(7):
        z = -8.57+k*2.724
        y = 11.20+.055*k
        ceiling.box((-8.65,y,z),(8.65,y+.35,z+2.45),keep="DFBLR")
        for s in (-1,1):
            trim.box((s*8.51,y-.042,z+.057),(s*8.56,y,z+2.396),keep="DLR")
            for x in (3.65,7.21):
                black.tube((s*x,y-.035,z+1.22),(s*x,y+.015,z+1.22),.127,12)
                leds.tube((s*x,y-.039,z+1.22),(s*x,y-.036,z+1.22),.061,12)
                c.area((s*x,y-.063,z+1.22),(s*x,0.,z+1.2),85,.12, color=c.SILK,spread=81)
        c.area((0.,y+.13,z+2.52),(0.,12.17,z+2.75), 183.,16.73,.08, color=(1.,.58,.33),spread=140)
        leds.box((-8.46,y+.034,z+2.46),(8.46,y+.069,z+2.47),keep="BD")
    # Recessed rear projection port, sound absorption and a service hatch.
    wall.box((-10.2,6.34,BACK),(10.20,12.22,BACK+.1), keep="F")
    # Recessed booth glazing is low-reflection. A polished metal border around a
    # large flat GGX panel would cast two distracting hotspots into the rear rows.
    glass = c.Batch("IMAX_Booth", c.unlit("M_BoothGlass",(.005,.007,.012)))
    lens = c.Batch("IMAX_OpticalPort", c.unlit("M_ProjectionPort",(.37,.53,.76)))
    for x in (-7.4,-5.25,-3.62,3.62,5.25,7.4):
        trim.box((x-.018,6.4,10.537),(x+.018,11.88,BACK),keep="LRF")
    for sign in (-1,1):
        x = sign*6.32
        wall.box((x-.89,6.48,10.43),(x+.89,11.38,BACK),keep="LRF")
        for k in range(11):
            xc = x-.81+.162*k
            black.box((xc-.04,6.48,10.385),(xc+.04,11.38,10.44),keep="LRF")
        c.area((x,11.43,10.09),(x,8.92,10.432),52.,1.3,.08,c.SILK,99)
        # Return-air slots and a small pair of observation windows.
        x = sign*2.37
        for k in range(7):
            y = 10.34+k*.069
            black.box((x-1.02,y,10.553),(x+1.02,y+.041,BACK),keep="DFU")
        c.area((x,11.58,9.39),(x,9.08,10.68),14,.45,color=c.SILK,spread=84)
    for x,width in ((-2.32,.79),(0.,1.07),(2.32,.79)):
        # Port reveal, rubber gasket and a ledge with a narrow metal inlay.
        black.box((x-width-.09,8.89,10.492),(x+width+.09,9.97,BACK),keep="RLDFU",bevel=.023,segments=1)
        glass.box((x-width,8.97,10.482),(x+width,9.89,10.494),keep="F")
        black.box((x-width-.14,8.858,10.303),(x+width+.14,8.936,10.627),keep="DFULR")
        trim.box((x-width-.146,8.882,10.297),(x+width+.146,8.896,10.329),keep="DFU")
        if x:
            for k in range(4):
                glass.box((x-width+.44*k,8.979,10.463),(x-width+.068+.44*k,9.86,10.482),keep="LRF")
            for y in (9.11,9.17):
                black.box((x-.77,y,10.447),(x+.76,y+.019,10.487),keep="DFU")
    # Twin recessed lens barrels, black masks and a cool glint deep in each optic.
    for x in (-.42,.42):
        for r,z,depth,part in ((.229,10.404,.105,black),(.204,10.392,.019,trim),
                              (.192,10.291,.104,black),(.165,10.283,.017,glass),
                              (.137,10.279,.012,black),(.104,10.272,.012,lens)):
            part.tube((x,9.44,z),(x,9.44,z+depth),r,24)
        lens.box((x-.021,9.215,10.429),(x+.021,9.229,10.48), keep="F")
    glass.finish()
    lens.finish()


def bake_far_upholstery(template):
    """Bake a representative backlit chair with surrounding occluders.

    The actual movie contribution varies at runtime. One soft key establishes
    the grazing angle at the top of the headrest and the shadows in the seams.
    """
    template.hide_render = False
    template.location = c.xyz(100.,0.,0.)
    neighbours = []
    for x in (-1,0,1):
        for z in (-1,0,1):
            if not (x or z):
                continue
            other = c.link(bpy.data.objects.new("BounceNeighbour", template.data))
            other.location = c.xyz(100.+x*PITCH, .62*z, ROW_PITCH*z)
            neighbours.append(other)
    c.area((100.,2.30,-2.63),(100.,.62,0.), 47., 3., .74, (.92,.95,1.),125)
    c.area((100.,2.82,.02),(100.,.55,0.), 5.7, 2., .8, c.SILK,130)
    c.area((100.,1.28,1.24),(100.,.80,.0), 1.34, 2., .75, (.86,.85,1.),124)
    for sign in (-1,1):
        c.area((100.+sign*1.18,1.23,.02),(100.,.68,0.), 1.8, .14, .84, c.SILK,140)
    c.bake_room([(template,1024,None,.72)],matte=(template.name,))
    for other in neighbours:
        bpy.data.objects.remove(other, do_unlink=True)
    template.location = c.xyz(0.,0.,0.)


def main():
    c.setup("imax")
    carpet = c.Batch("IMAX_Wool",c.tile("imax_cinema_carpet",2048,normal=.36,rough=.92,normal_size=1024),.52)
    velvet = c.Batch("IMAX_Velvet",c.tile("oxblood_velvet",1024,normal=.38,rough=.84))
    wall = c.Batch("IMAX_Baffles",c.tile("imax_acoustic_wall",1024,rough=.81),.5)
    ceiling = c.Batch("IMAX_Clouds",c.solid("M_Ceiling",(.076,.082,.113),.86))
    trim = c.Batch("IMAX_Champagne",c.tile("anodized_bronze",512),.8)
    black = c.Batch("IMAX_Graphite",c.solid("M_Graphite",(.013,.014,.020),.45,.40))
    leds = c.Batch("IMAX_Opal",c.unlit("M_WayLights",(.82,.355,.103)))
    stage(carpet,wall,velvet,trim,black,leds)
    auditorium(carpet,trim,black,leds)
    side_walls(wall,trim,black,leds)
    overhead(wall,ceiling,trim,black,leds)
    floor, fabric, walls, clouds = carpet.finish(), velvet.finish(72), wall.finish(), ceiling.finish()
    trim.finish()
    black.finish()
    leds.finish()
    originals, copies = seats()
    # The probe and the contact maps see the same 16 + 114 chairs as the headset.
    c.previews("imax", [
        ("cover", (0.,6.60,8.14),(0.,5.13,-10.6),89.),
        ("center", (0.,4.395,3.7), (0.,5.12,-10.6),94.),
        ("front", (0.,2.46,-.74), (0.,5.50,-10.60),100.),
        ("side", (4.70,5.10,5.18), (0.,5.50,-10.60),96.),
        ("aisle", (-.56,4.395,3.7), (-9.,4.3,-.2),91.),
        ("reverse", (0.,2.46,-.74), (0.,7.,10.62),101.),
    ], SCREEN, strength=2.25, exposure=.22)
    if c.PREVIEW:
        return
    c.probe("imax", (0.,5.18,2.65))
    c.bake_room([(floor,4096,None,1.13),(walls,2048,None,1.15),
                 (fabric,768,.32,1.),(clouds,1024,None,.85)],
                matte=(floor.name,walls.name,clouds.name))
    for obj in copies:
        bpy.data.objects.remove(obj, do_unlink=True)
    for obj in originals:
        obj.hide_render = False
    bake_far_upholstery(originals[1])
    c.export("imax","imax_theater.glb")


if __name__ == "__main__":
    main()
