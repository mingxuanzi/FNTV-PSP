"""Room-local chair layout. Keep in sync with ImmersiveCinemaRig.kt."""

PITCH, ROW_PITCH = .94, 1.48
ROWS, HALF_ROW, HERO_COUNT = 10, 6, 16
POSITIONS = tuple((r, s) for r in range(ROWS) for s in range(-HALF_ROW, HALF_ROW + 1))


def riser(row):
    return .30 + row*.45 + .025*row*row


def row_z(row):
    return -3.60 + ROW_PITCH*row


def seat_scale_y(row, col, eye):
    # The occupied seat has a low back to clear the viewer's head on a turn.
    if abs(PITCH*col-eye[0]) < PITCH/2 and abs(row_z(row)-eye[2]) < ROW_PITCH/2:
        return (eye[1] - riser(row) - .365) / 1.11
    return 1.


def hero_slots(eye):
    def distance(index):
        row, col = index
        return ((PITCH*col - eye[0])**2 + (riser(row) + 1. - eye[1])**2 + (row_z(row) - eye[2])**2)
    return set(sorted(POSITIONS, key=distance)[:HERO_COUNT])
