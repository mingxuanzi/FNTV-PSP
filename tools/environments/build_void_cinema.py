"""Build the black screening room. The live reflection is generated from the film in the Stage."""
import sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import cinema_scene as c


def main():
    c.setup("void")
    stone = c.tile("obsidian_void_floor", size=2048, normal=.44, normal_size=1024)
    floor = c.Batch("Void_Obsidian", stone, .35)
    # A single plane. Keep every edge beyond the radius of both bounded lights.
    floor.box((-22., -.12, -10.4), (22., 0., 15.), keep="U")
    floor.finish()
    c.previews("void", [
        ("cover", (0.,1.65,1.60), (0.,2.8,-9.60), 86.),
        ("close", (0.,1.55,-2.), (0.,3.2,-9.6), 101.),
        ("low", (0.,.88,-.2), (0.,2.65,-9.60), 95.),
        ("far", (0.,1.85,5.2), (0.,2.9,-9.60), 78.),
    ], (3.95, -9.60, 12.8, 7.2, 0.), strength=2.2)
    if not c.PREVIEW:
        c.export("void","void_cinema.glb", has_probe=False)


if __name__ == "__main__":
    main()
