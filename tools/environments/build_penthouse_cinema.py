"""Warm stone, fluted walnut and brushed metal above Victoria Harbour at night. Blender 5.1, metres."""
import math
import sys
from pathlib import Path

import bpy
import numpy as np

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import cinema_scene as c

FRONT, BACK, SIDE, TOP = -5.2, 5.4, 4.4, 3.65
SCREEN = (1.82, -5.04, 4.60, 2.59, 0.)
SOFFIT = 3.31


def facade(stone, wood, black, bronze, leds):
    # A recessed screen against four tall book-matched stone returns. Keep the matte at least
    # 22 mm behind the video. The outer surface behind the bias lights is another 11 cm back.
    shadow = c.Batch("PH_Aperture", c.unlit("M_OpticalBlack", (.0006,.0005,.0005)))
    shadow.box((-2.36,.468,-5.094),(2.36,3.172,-5.062),keep="BLRDU")
    shadow.finish()
    for s in (-1,1):
        stone.box((0.,0.,FRONT-.08),(s*1.405,SOFFIT,FRONT), keep="B",offset=.23*s)
        stone.box((s*1.409,0.,FRONT-.08),(s*2.795,SOFFIT,FRONT), keep="BLR", offset=.13*s)
        black.box((s*1.404,0.,FRONT-.012),(s*1.411,SOFFIT,FRONT-.006),keep="B")
        black.box((s*2.355,.454,-5.102),(s*2.374,3.185,-5.052),bevel=.003)
        # Narrow side wash directed outward across the stone and up the fluted timber.
        c.area((s*2.342,1.82,-5.125), (s*2.64,1.82,-5.20), 11.,.037,2.65,spread=141)
        bronze.box((s*2.78,.0,-5.206),(s*2.825,SOFFIT,-5.14),keep="BLR")
        black.box((s*2.80,0.,-5.21),(s*SIDE,SOFFIT,-5.176),keep="B")
        for i in range(14):
            x = s*(2.886+i*.105)
            wood.box((x-.036,.022,-5.179),(x+.036,SOFFIT,-5.067),keep="LRB",offset=.127*i)
        leds.box((s*2.86,.12,-5.084),(s*2.842,3.28,-5.071),keep="BLR")
        c.area((s*3.54,3.24,-4.862), (s*3.54,1.8,-5.17), 18.,1.31,.045,spread=97)
    for y in (.458,3.17):
        black.box((-2.366,y,-5.102),(2.366,y+.014,-5.052),bevel=.003)
    for y, direction in ((.483,-1),(3.14,1)):
        c.area((0.,y,-5.122),(0.,y+direction*.11,FRONT),8.,4.61,.026,spread=122)
    # A wall-hung credenza, drawer gaps and recessed brass grip.
    black.box((-2.37,.109,-5.197),(2.37,.393,-4.794),bevel=.006)
    for i in range(6):
        x = -2.36+i*.787
        wood.box((x,.124,-4.80),(x+.779,.369,-4.781),bevel=.003,segments=1,offset=.211*i)
    bronze.box((-2.342,.373,-4.808),(2.342,.383,-4.789),keep="BU")
    leds.box((-2.298,.097,-4.899),(2.298,.109,-4.87),keep="BD")
    c.area((0.,.093,-4.877), (0.,0.,-4.67),17.5,4.62,.021,spread=145)
    # Acoustic fabric center grille and coaxial speaker cones with brushed surround rings.
    black.box((-.74,.395,-5.01),(.74,.484,-4.851),bevel=.018)
    bronze.box((-.071,.418,-4.856),(.071,.436,-4.848),keep="B")
    for s in (-1,1):
        x = s*2.67
        black.box((x-.148,.034,-4.994),(x+.148,1.327,-4.57), bevel=.026)
        black.box((x-.172,0.,-5.02),(x+.172,.04,-4.552),bevel=.011)
        for y,r in ((.335,.103),(.642,.103),(.949,.091),(1.183,.048)):
            center = (x,y,-4.57)
            bronze.lathe(center, [(r*1.07,-.003),(r*1.052,.016),(r*.99,.022),
                                 (r*.942,.018)],count=24,axis="Z")
            black.lathe(center,[(r*.95,.013),(r*.84,.026),(r*.70,.021),(r*.40,.008),
                                (r*.22,.029),(.0005,.034)],count=24,axis="Z")
        bronze.box((x-.046,1.267,-4.575),(x+.046,1.281,-4.567),keep="B")


def ceiling_and_cove(plaster, black, bronze, leds):
    plaster.box((-SIDE,TOP,FRONT-.1), (SIDE,TOP+.1,BACK),keep="D")
    # The dropped fascia has a continuous physical return behind the lip of the light well.
    for s in (-1,1):
        x = s*3.93
        plaster.box((s*3.83,SOFFIT,FRONT-.03),(s*SIDE,TOP, BACK),keep="LRD")
        plaster.box((s*3.66,SOFFIT,FRONT-.03),(s*3.83,3.408,BACK),keep="DLR")
        bronze.box((s*3.651,3.309,FRONT),(s*3.669,3.327,BACK),keep="LRD")
        leds.box((s*3.722,3.407,-4.53),(s*3.751,3.424,4.68),keep="LRU")
        c.area((s*3.696,3.439,.1),(s*3.48,3.64,.1),83.,.045,9.38,spread=158)
        for front in (-4.35,-2.32,-.25,1.82,3.89):
            black.tube((x,3.283,front),(x,3.318,front),.091,18)
            bronze.tube((x,3.28,front),(x,3.284,front),.079,18)
            leds.tube((x,3.276,front),(x,3.28,front),.047,16)
            c.area((x,3.267,front),(s*3.64,.0,front),12.,.094,color=c.SILK,spread=71)
    for z,s in ((FRONT-.08,1),(BACK,-1)):
        plaster.box((-3.84,SOFFIT,z),(3.84,TOP,z+s*.587),keep="DFB")
        plaster.box((-3.66,SOFFIT,z+s*.585),(3.66,3.408,z+s*.751),keep="DFB")
        bronze.box((-3.656,3.309,z+s*.737),(3.656,3.327,z+s*.763),keep="FBD")
        leds.box((-3.72,3.407,z+s*.63),(3.72,3.42,z+s*.67),keep="UF")
        c.area((0.,3.427,z+s*.696), (0.,3.649,z+s*.93),61.,7.36,.05,spread=158)
    # Thin black HVAC shadow lines visible from the seats looking up.
    for s in (-1,1):
        for k in range(3):
            x = s*(2.772+.033*k)
            for z in (-3.10,2.72):
                black.box((x,3.644,z),(x+.014,3.66,z+1.46),keep="D")



def tint_vertices(obj, tint):
    """The same linear radiance multiplier is read by Cycles and by the unlit GPU shader."""
    mesh = obj.data
    attr = mesh.color_attributes.new(name="CinemaTint", type="BYTE_COLOR", domain="POINT")
    for i, vertex in enumerate(mesh.vertices):
        x, z, y = vertex.co
        attr.data[i].color = (*tint(x, y, -z), 1.)


def skyline():
    # One unbroken, inward-facing 168° arc. The nearest seat can see over 75°
    # to either side at the jambs. The caps include leaning and standing users.
    path = c.HERE / "assets" / "victoria_peak_night_12k.jpg"
    mat = c.unlit("M_PH_CitySkyline", (1.,1.,1.), c.texture(path,12288))
    batch = c.Batch("PH_Skyline", mat)
    # A low horizon keeps the harbour below eye level. Continue the dark sky
    # above the towers without stretching the lit building facades. The last
    # columns of the photograph always stay outside the clear aperture.
    # Elevation, texture V (bottom up), linear night adaptation.
    bands = [
        (-65.,.0005,(.003,.004,.008)), (-40.,.015,(.24,.28,.36)),
        (-20.,.310,(.84,.91,1.)), (-6.,.510,(.89,.94,1.)),
        (1.,.615,(.77,.83,1.)), (5.,.675,(.54,.64,.87)),
        (9.,.735,(.34,.43,.68)), (12.,.780,(.123,.183,.374)),
        (18.,.843,(.031,.060,.147)), (27.,.92,(.010,.021,.066)),
        (42.,.975,(.002,.005,.021)), (67.,.9995,(.001,.002,.006)),
    ]
    radius, horizon = 64., 1.36
    def point(u,v):
        a = math.radians(84.-u*168.)
        b = math.radians(bands[round(v*(len(bands)-1))][0])
        ring = radius*math.cos(b)
        return -ring*math.cos(a), horizon+radius*math.sin(b), ring*math.sin(a)
    batch.grid(56, len(bands)-1, point,
               lambda u,v:(.0003+.9994*u,bands[round(v*(len(bands)-1))][1]), (1,0,0))
    obj = batch.finish()
    tint_vertices(obj, lambda x,y,z:min(bands, key=lambda b:abs(horizon+radius*math.sin(math.radians(b[0]))-y))[2])
    tree = mat.node_tree
    rgb = tree.nodes.new("ShaderNodeVertexColor")
    rgb.layer_name = "CinemaTint"
    attenuate = tree.nodes.new("ShaderNodeMixRGB")
    attenuate.blend_type = "MULTIPLY"
    attenuate.inputs[0].default_value = 1.
    source = next(n for n in tree.nodes if n.type=="TEX_IMAGE")
    sky = next(n for n in tree.nodes if n.type=="BACKGROUND")
    tree.links.new(source.outputs["Color"], attenuate.inputs[1])
    tree.links.new(rgb.outputs["Color"], attenuate.inputs[2])
    tree.links.new(attenuate.outputs[0], sky.inputs["Color"])

    def export_sky():
        # Keep an embedded photographic fallback for ordinary GLB viewers.
        # The headset loads the complete prefiltered ASTC mip chain separately.
        tree.links.new(source.outputs["Color"], sky.inputs["Color"])
        source.image = c.texture(path,3072)
    return export_sky


GLASS_X = -SIDE + .046
SILL, HEAD = .103, SOFFIT - .116
RECESS = .018
BAYS = 6


def glazing(bronze, black):
    # Structural pieces, pressure caps, seals and the actual pane quads share
    # one cut list. End jambs enter the walls. Glass bites into the aluminium
    # pocket by 18 mm on all four sides and cannot lift off under parallax.
    start, stop = FRONT+.047, BACK-.047
    rails = [start+i*(stop-start)/BAYS for i in range(BAYS+1)]
    half = [.079] + [.040]*(BAYS-1) + [.079]
    outer, nose = -SIDE-.045, -SIDE+.161
    lo, hi = FRONT-.044, BACK+.044
    for low,high in ((-.025,SILL),(HEAD,SOFFIT+.027)):
        bronze.box((outer,low,lo),(nose,high,hi),bevel=.004,segments=1)
    # Fully enclosed setting blocks. At grazing angles there is no open
    # underside to the head, nor light between the seal and the stepped sill.
    for low,high in ((SILL-.019,SILL+.012),(HEAD-.012,HEAD+.019)):
        black.box((GLASS_X-.029,low,lo),(GLASS_X+.036,high,hi))
    for i,(z,width) in enumerate(zip(rails,half)):
        depth = nose-.009 if i in (0,BAYS) else nose-.024
        bronze.box((outer+.008,SILL-.026,z-width),(depth,HEAD+.026,z+width),bevel=.005,segments=1)
        black.box((GLASS_X-.023,SILL-.017,z-width-.012),(GLASS_X+.025,HEAD+.017,z+width+.012))
        # Raised face plate, slightly wider at each end where it meets the wall.
        bronze.box((depth-.009,SILL-.007,z-width+.009),(depth+.007,HEAD+.007,z+width-.009),
                   bevel=.0024,segments=1)
    mat = c.solid("M_WindowGlass",(.016,.022,.032),.09,.18)
    panes = c.Batch("PH_WindowGlass", mat)
    for i in range(BAYS):
        left = rails[i]+half[i]-RECESS
        right = rails[i+1]-half[i+1]+RECESS
        panes.grid(1,1,lambda u,v:(GLASS_X, SILL-RECESS+v*(HEAD-SILL+2*RECESS),
                                   left+(right-left)*u),lambda u,v:(u,v),(1,0,0))

    # Sparse, geometrically mirrored practicals behind the glass. They have real
    # binocular parallax and disappear behind the opaque mullions. Their soft
    # falloff and the pane tint occupy the same additive draw, with no scene copy.
    def virtual(x):
        return GLASS_X*2.-x
    for z in (-4.35,-2.32,-.25,1.82,3.89):
        x = virtual(3.93)
        panes.grid(6,4,lambda u,v:(x,3.276+(v-.5)*.068,z+(u-.5)*.214),
                   lambda u,v:(u,v), (1,0,0))
    line = virtual(3.696)
    panes.grid(1,4,lambda u,v:(line,3.397+(v-.5)*.174,-4.53+u*9.21),
               lambda u,v:(u,v),(1,0,0))
    def glass_tint(x,y,z):
        if abs(x-GLASS_X)<.01:
            # Store transmission separately from the bright reflected lamps
            # in the same normalized attribute. Compensate the runtime gain so
            # lifting the reflected lights does not lift the black sky.
            return .012/2.8,.031/2.8,.075/2.8
        if abs(x-line)<.01:
            gain=.173*math.exp(-((y-3.397)/.038)**2)
        else:
            dz=min(abs(z-centre) for centre in (-4.35,-2.32,-.25,1.82,3.89))
            gain=.69*math.exp(-((y-3.276)/.015)**2-(dz/.044)**2)
        return gain,gain*.74,gain*.405
    glass = panes.finish()
    tint_vertices(glass, glass_tint)
    glass.hide_render = True


def windows(bronze, black, curtain):
    prepare_sky_export = skyline()
    glazing(bronze, black)

    # A continuous flush track and full, weighted linen drops with curved pleats.
    bronze.box((-4.258,3.235,FRONT),(-4.157,3.337,BACK),keep="DRL")
    for start,sign in ((-5.136,1),(5.34,-1)):
        def folds(u,v):
            a = math.tau*7.*u+.3*math.cos(v*5+u*2)
            x = -4.20+.074*math.sin(a)+.017*math.cos(2*a)+.06*(1.-v)**3
            y = .026+v*3.212+.017*math.sin(a)*(1-v)
            z = start+sign*(.905-.156*v)*u
            return x,y,z
        curtain.grid(84,8,folds,lambda u,v:(2.17*u,2.1*v),(1,0,0))
        curtain.grid(10,1,lambda u,v:(-4.396+(.196+.06*(1-v)**3)*u,.026+v*3.212,
                                       start+sign*(.905-.156*v)+sign*.027*math.sin(4*math.pi*u)),
                     lambda u,v:(.23*u,2.10*v),(0,0,sign))
    # Sky irradiance arrives through the opening. The skyline itself stays self-luminous.
    c.area((-4.97,2.6,.10),(1.42,.48,.10), 102.,2.8,9.9,(.34,.58,1.),144)
    return prepare_sky_export


def gallery(plaster, wood, bronze, black, leds):
    plaster.box((SIDE,.0,FRONT-.1),(SIDE+.1,TOP,BACK),keep="L")
    # Three large panels separated by narrow bronze shadows, flanked by acoustic louvers.
    for j in (-1,0,1):
        z = j*1.506+.08
        plaster.box((4.283,.115,z-.746),(4.398,3.305,z+.746),keep="FLBD")
    for i in range(4):
        z = -2.179+i*1.506
        bronze.box((4.30,.09,z-.009),(4.39,3.31,z+.009),keep="L")
    for start in (-5.10,2.37):
        for k in range(26):
            z = start+.112*k
            wood.box((4.279,.101,z-.032),(4.4,3.312,z+.032),keep="FLB",offset=.171*k)
    for z in (-1.426,1.586):
        # Twin opaline sconces with a floating brass centre and scalloped grazing washes.
        bronze.box((4.18,1.395,z-.048),(4.30,2.215,z+.048),bevel=.014)
        leds.tube((4.174,1.51,z),(4.174,2.099,z),.024,14)
        for y,k in ((2.213,1),(1.394,-1)):
            c.area((4.208,y+k*.016,z),(4.286,y+k*.53,z),8.,.068,spread=87)
    # Sculpted circular wall relief. Staggered rings produce changing highlights in stereo.
    for j,(y,z,r) in enumerate(((1.76,.02,.502),(1.76,-.15,.34),(1.76,-.28,.156))):
        x = 4.272-j*.045
        target = bronze if j!=1 else black
        target.tube((x,y,z),(x-.046,y,z),r,56,r-.008)
    c.area((4.035,3.247,.08),(4.285,1.69,.1),10.,.16,spread=65)
    # A dark skirting hides the expansion gap between timber decking and plaster.
    bronze.box((4.23,.0,FRONT),(4.414,.114,BACK),keep="LU")
    bronze.box((-4.344,.0,5.328),(4.33,.114,5.411),keep="FU")



def library(plaster, wood, bronze, black, leds, marble, hide):
    # A recessed display library behind the counter. Books and thrown ceramics share the
    # same material batches as the room. No alpha-cutout foliage cards or extra decals.
    plaster.box((-4.45,0.,BACK),(SIDE,TOP,BACK+.12),keep="F")
    for s in (-1,1):
        wood.box((s*2.58,0.,5.322),(s*4.211,SOFFIT,5.402),keep="F")
        for k in range(5):
            x = s*(2.65+.313*k)
            bronze.box((x,.095,5.309),(x+.014,SOFFIT,5.348),keep="F")
        bronze.tube((s*3.54,.98,5.214),(s*3.54,1.655,5.214),.018,10)
        for y in (1.02,1.62):
            bronze.tube((s*3.54,y,5.214),(s*3.54,y,5.334),.017,8)
    wood.box((-2.61,.041,4.925),(2.61,.764,5.404),keep="FLRU")
    for i in range(7):
        x = -2.564+i*.732
        wood.box((x,.096,4.9),(x+.724,.71,4.93),keep="FLRU",offset=.124*i)
    for i in range(5):
        x = -2.58+i*1.29
        wood.box((x-.028,.75,4.948),(x+.028,3.313,5.4),keep="LRF")
    for j in range(5):
        y = .777+j*.624
        wood.box((-2.59,y,4.921),(2.59,y+.032,5.4),keep="FDU")
        if j==0:
            continue
        leds.box((-2.527,y-.009,5.091),(2.527,y,5.111),keep="DF")
        c.area((0.,y-.025,5.135),(0.,y-.38,5.37),7.,5.01,.018,spread=127)
        for k in range(4):
            left = -2.514 + k*1.29
            base = y-.592
            # Each bay has a different silhouette even in low light. All pieces
            # sit on the same shelf datum and use the existing room materials.
            arrangement = (
                ("albums", "urn", "bindings", ""),
                ("pair", "books", "ring", "atlas"),
                ("folios", "platter", "carafes", "novels"),
                ("bowl", "", "volumes", "bottle"),
            )[j-1][k]
            volumes = {"bindings": (9,.32), "books": (6,.17),
                       "novels": (12,.24), "volumes": (7,.44)}
            if arrangement in volumes:
                count, inset = volumes[arrangement]
                x = left+inset
                for i in range(count):
                    w = .046+.023*(.5+.5*math.sin(i*31.67+k*9+j*12))
                    h = .243+.028*j+.064*math.sin(3*i+j)+.023*math.cos(i*k+.24)
                    z = 5.057+.024*math.sin(i+j*.45)
                    cover = (hide,wood,black,wood,hide,black,black)[(i+2*k+j)%7]
                    cover.box((x,base,z),(x+w,base+h,z+.198),keep="FULR")
                    bronze.box((x+.008,base+h-.054,z-.002),(x+w-.008,base+h-.047,z+.002),keep="F")
                    if i%3:
                        bronze.box((x+.008,base+.048,z-.002),(x+w-.008,base+.052,z+.002),keep="F")
                    x += w+.003
                if arrangement == "books":
                    # A low brass bookend and a small black stone sphere.
                    bronze.box((x,base,5.03),(x+.014,base+.184,5.207),keep="FULR")
                    black.lathe((x+.154,base,5.126),
                        [(.058,0.),(.109,.052),(.12,.11),(.105,.172),(.06,.214),(.001,.23)],18)
            elif arrangement == "ring":
                marble.box((left+.444,base,5.076),(left+.746,base+.052,5.258),bevel=.006,segments=1)
                bronze.lathe((left+.595,base+.247,5.14), [
                    (.16,0.),(.196,0.),(.20,.006),(.20,.038),(.196,.044),(.16,.044),
                    (.156,.04),(.156,.005),(.16,0.)],28,axis="Z")
            elif arrangement in ("urn","pair","carafes","bottle"):
                vessels = {
                    "urn": ((marble,.43,.194,.375,.54),),
                    "pair": ((marble,.55,.145,.374,.26),(black,.875,.113,.256,.51)),
                    "carafes": ((bronze,.39,.082,.267,.46),(black,.64,.129,.456,.27)),
                    "bottle": ((marble,.714,.118,.402,.26),),
                }
                for mat,x,r,h,neck in vessels[arrangement]:
                    # Distinct shoulders, necks, hollow lips and a recessed foot.
                    mat.lathe((left+x,base,5.167),
                        [(.61*r,0.),(.61*r,.012),(.87*r,h*.142),(r,h*.399),(.94*r,h*.55),
                         (.71*r,h*.68),(neck*r,h*.79),(neck*r,h),(neck*r-.01,h),
                         (neck*r-.01,h-.12)],22)
            elif arrangement:
                count, center, width = {"albums": (5,.71,.44), "atlas": (3,.41,.50),
                    "folios": (4,.59,.39), "bowl": (1,.52,.39), "platter": (0,.67,0.)}[arrangement]
                for i in range(count):
                    offset = .014*math.sin(i*3+k+j)
                    x = left+center-width*.5+offset
                    cover = (hide,wood,black,wood,hide)[(i+j)%5]
                    cover.box((x,base+i*.052,5.043+offset),(x+width,base+(i+1)*.052,5.318),keep="FULR")
                if arrangement != "atlas":
                    radius = .227 if arrangement=="platter" else (.166 if arrangement=="bowl" else .127)
                    mat = {"platter": black,"folios": marble}.get(arrangement, bronze)
                    mat.lathe((left+center,base+count*.052,5.164),
                        [(.37*radius,0.),(.39*radius,.014),(radius,.074),(radius,.084),
                         (radius-.01,.084),(.37*radius,.026),(.001,.026)],22)
    # Three padded high stools at the exact bar position, with foot rings.
    marble.box((-1.92,.978,2.299),(2.52,1.045,3.0),bevel=.014,segments=3)
    # The marble edge projects beyond the apron. The inset plinth sits on the
    # oak, with fluted fronts and an indirect brass reveal below the slab.
    black.box((-1.806,0.,2.389),(2.406,.106,2.657),keep="FBLR")
    wood.box((-1.84,.081,2.354),(2.44,.978,2.684),bevel=.018,segments=1)
    bronze.box((-1.828,.082,2.342),(2.428,.113,2.369),keep="FLR")
    bronze.box((-1.831,.925,2.343),(2.431,.945,2.376),keep="FLRD")
    for k in range(48):
        cx = -1.773 + k*.088
        wood.box((cx-.033,.127,2.327),(cx+.033,.92,2.362),keep="FLRUD",offset=.193*k)
    leds.box((-1.782,.971,2.308),(2.382,.978,2.319),keep="D")
    c.area((.3,.959,2.305),(.30,.52,2.35),4.8,4.05,.016,c.WARM,122)

    bronze.tube((-1.524,.214,2.82),(2.143,.214,2.82),.021,12)
    for x in (-1.41,.30,2.02):
        bronze.tube((x,.214,2.82),(x,.214,2.662),.023,10)
    for x in (-1.08,.4,1.88):
        black.lathe((x,0.,3.31), [(.31,0.),(.31,.021),(.08,.044),(.042,.073),(.042,.726),(.207,.75)],20)
        hide.lathe((x,.738,3.31), [(.22,0.),(.253,.016),(.257,.071),(.238,.091),(.001,.091)],28)
        bronze.lathe((x,.276,3.31), [(.204,0.),(.215,.008),(.215,.018),(.201,.023),(.198,.003)],20)
        bronze.tube((x-.21,.286,3.31),(x+.21,.286,3.31),.011,8)



def woven_throw():
    """A folded wool throw with a selvedge and pinstripes woven into the twill.

    The stitches and yarn are bake inputs only. The folds, rolled hems and the
    shadows cast onto the cushions survive export in one static diffuse draw.
    """
    width, height = 1024, 2048
    u = np.linspace(0.,1.,width,dtype=np.float32)[None,:]
    v = np.linspace(0.,1.,height,dtype=np.float32)[:,None]
    border = np.minimum(v,1.-v)
    ink = ((border>.041)&(border<.047)) | ((border>.069)&(border<.092))
    cream = ((border>.096)&(border<.099)) | ((border>.034)&(border<.037))
    ochre = ((border>.051)&(border<.057)) | ((border>.106)&(border<.109))
    yarn = np.full((height,1,3),(.223,.168,.117),dtype=np.float32)
    yarn[ink], yarn[cream], yarn[ochre] = (.034,.028,.026),(.58,.483,.36),(.38,.21,.083)
    # Reverse the warp at 17 mm intervals. Long colour variations follow the weft.
    rng = np.random.default_rng(358)
    twill = np.abs((u*19.0)%1.-.5)
    nap = (.922+.135*np.cos(math.tau*(v*140+3.*twill))+
           .086*np.sin(math.tau*184*u)+.115*rng.standard_normal((height,width),dtype=np.float32)+
           .07*rng.standard_normal((height,1),dtype=np.float32))
    hem = np.minimum(np.minimum(u,1.-u),border*2.)
    nap *= 1.-.32*np.exp(-((hem-.016)/.003)**2)+.17*np.exp(-((hem-.009)/.004)**2)
    rgba = np.ones((height,width,4),dtype=np.float32)
    rgba[:,:,:3] = yarn * np.maximum(.32,nap)[:,:,None]
    weave = bpy.data.images.new("Twill",width=width,height=height,alpha=False,float_buffer=True)
    weave.colorspace_settings.name = "Non-Color"
    weave.pixels.foreach_set(rgba.ravel())
    mat = c.solid("Twill",(.2,.2,.2),.94)
    tree = mat.node_tree
    tree.links.new(c.image_node(tree,weave),tree.nodes.get("Principled BSDF").inputs["Base Color"])
    cloth = c.Batch("PH_Throw",mat)

    # Section through the cushion, small dip into the seam, then over the rear bolster.
    # Use arc length for the UVs, so the weave doesn't stretch as it bends over the top.
    yz = np.array([(.55,.561),(.626,.594),(.71,.629),(.805,.667),(.868,.69),
                   (.912,.729),(.942,.773),(.954,.816),(.952,.857),(.944,.893),
                   (.939,.936),(.946,1.00),(.941,1.035),(.934,1.053),(.913,1.069),
                   (.884,1.076),(.83,1.078),(.52,1.08),(.235,1.088)])
    arc = np.r_[0.,np.cumsum(np.linalg.norm(np.diff(yz,axis=0),axis=1))]
    arc /= arc[-1]
    dy,dz = np.gradient(yz,arc,axis=0).T
    def point(s,v):
        u = 1.-s
        edge = 2.*u-1.
        x = .553+.651*u+.146*v+.024*math.sin(5.*v+2.*u)+.034*edge*v*v
        y,z = (np.interp(v,arc,a) for a in yz.T)
        angle = math.atan2(-np.interp(v,arc,dy), np.interp(v,arc,dz))
        phase = u*math.tau*(4.25+.39*math.cos(v*5.)) + 3.1*v + .58*math.sin(8.*u+3.*v)
        drape = (.55+.45*math.cos(phase))**2 + .38*(.5+.5*math.sin(phase*.64+.9))
        ripple = .0025*math.cos(2.2*phase+1.4*v)
        offs = .001 + (.015+.026*abs(2*v-1)) * drape + ripple
        offs += .004*math.exp(-((abs(edge)-.964)/.023)**2)
        offs -= .021*(abs(edge)**50 + (2*v-1)**36)
        y += offs*math.cos(angle) + v**4*(.076*edge+.011*math.cos(phase)+.07*edge**2)
        z += offs*math.sin(angle)
        return x,y,z
    cloth.grid(68,54,point,lambda u,v:(.002+.996*(1.-u),.001+.998*v),(0,0,0))
    return cloth.finish(72)


def furnishings(leds):
    sofa = c.tripo("ph_sofa","PH_TripoSofa", (.20,.020,.48),width=3.02)
    c.tripo("ph_lounge_chair","PH_TripoLoungeChair",(-2.82,0.,-.54),height=.88,yaw=42)
    c.tripo("ph_coffee_table","PH_TripoCoffeeTable",(.12,.02,-1.08),width=1.48)
    lamp = c.tripo("ph_floor_lamp","PH_TripoFloorLamp",(-3.58,0.,-3.72),height=2.08,yaw=-132)
    c.tripo("ph_olive_tree","PH_TripoOliveTree",(3.48,0.,-3.42),height=1.92,yaw=35)
    # Fit the opal disk to the actual lower rim, not the centre of the metal shade.
    rim = np.array([(v.co.x,v.co.z,-v.co.y) for v in lamp.data.vertices if 1.566<v.co.z<1.598])
    if len(rim)<50:
        raise RuntimeError("Check the Arco shade position")
    low,high = rim.min(0),rim.max(0)
    x,_,z = .5*(low+high)
    y = low[1]
    leds.tube((x,y-.001,z),(x,y+.012,z),.224,32)
    c.area((x,y-.015,z),(x,.0,z),15.,.416,color=(1.,.58,.26),spread=135)
    return sofa


def main():
    c.setup("penthouse")
    floor = c.Batch("PH_Oak",c.tile("smoked_oak_floor",2048,normal=.35,normal_size=1024),.5)
    rug = c.Batch("PH_Cashmere",c.tile("cashmere_rug",1536,normal=.49,rough=.87),.75)
    stone = c.Batch("PH_Travertine",c.tile("vein_cut_travertine",1024,normal=.47),.45)
    plaster = c.Batch("PH_Plaster",c.tile("venetian_plaster",1024,rough=.77),.46)
    wood = c.Batch("PH_Walnut",c.tile("american_walnut",1024,rough=.46),.56)
    curtain = c.Batch("PH_Linen",c.tile("linen_portiere",768,rough=.85))
    bronze = c.Batch("PH_BrushedMetal",c.tile("anodized_bronze",512),.92)
    marble = c.Batch("PH_Marquina",c.tile("nero_marquina_marble",1536,normal=.41),.38)
    hide = c.Batch("PH_Hide",c.solid("M_Cognac",(.179,.054,.026),.45))
    black = c.Batch("PH_Graphite",c.solid("M_Graphite",(.012,.014,.017),.38,.29))
    leds = c.Batch("PH_Opaline",c.unlit("M_Opal",(.90,.495,.202)))
    floor.box((-SIDE,-.12,FRONT), (SIDE,0.,BACK), keep="U")
    rug.box((-2.02,.0,-2.415),(2.20,.020,1.594),bevel=.006)
    for s in (-1,1):
        x = .09+s*2.034
        hide.box((x-.005,.016,-2.344),(x+.005,.021,1.523),keep="U")
    for z in (-2.344,1.523):
        hide.box((-1.95,.016,z-.005),(2.125,.021,z+.005),keep="U")

    facade(stone,wood,black,bronze,leds)
    ceiling_and_cove(plaster,black,bronze,leds)
    prepare_sky_export = windows(bronze,black,curtain)
    gallery(plaster,wood,bronze,black,leds)
    library(plaster,wood,bronze,black,leds,marble,hide)
    sofa = furnishings(leds)
    throw = woven_throw()
    oak, wool, travertine = floor.finish(), rug.finish(), stone.finish()
    walls, walnut, linen = plaster.finish(), wood.finish(), curtain.finish(68)
    for batch in (bronze,marble,black,hide,leds):
        batch.finish()

    # Soft skylight reflected from the plaster enriches the leather, in contrast to the warm cove.
    c.area((-.4,3.58,2.74),(.0,.6,1.52),60.,4.32,1.62,(.70,.78,1.),spread=147)
    c.area((.0,3.54,-1.44),(.0,.72,-1.53),29.,5.62,1.6,c.SILK,spread=152)
    c.previews("penthouse", [
        ("cover", (.4,1.56,3.2),(-.76,1.49,-5.04),90.),
        ("sofa", (.1,1.18,.35),(0.,1.50,-5.04),96.),
        ("lounge",(-2.62,1.16,-.68),(0.,1.55,-5.04),93.),
        ("front",(.05,1.06,-1.95),(0.,1.82,-5.04),103.),
        ("window",(.1,1.18,.35),(-4.37,1.59,-1.96),100.),
        ("rear",(.1,1.18,.35),(.61,1.56,5.1),105.),
        ("gallery",(-2.62,1.16,-.68),(4.22,1.32,.06),96.),
    ],SCREEN,strength=1.84,exposure=-.12)
    if c.PREVIEW:
        return
    c.probe("penthouse",(.0,1.49,.07))
    # Keep the complete Tripo sofa in one draw. Its room-space UV1 includes the
    # shadow of the throw. At the bar this atlas replaces the leather BRDF. The
    # other three seats see the original PBR finish, normal and local AO on UV0.
    c.bake_room([(oak,1536,.72,.83),(wool,1024,.56,.65),(travertine,1536,None,1.03),
                 (walls,2048,None,1.21),(walnut,2560,None,1.98),(linen,1024,None,1.36),
                 (sofa,2560,None,.47),(throw,1536,None,1.02)],
                matte=(walls.name,walnut.name,travertine.name,linen.name,throw.name))
    prepare_sky_export()
    c.export("penthouse","penthouse_cinema.glb")


if __name__ == "__main__":
    main()
