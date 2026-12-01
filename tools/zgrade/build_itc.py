"""
ITC (Istraživačko-tehnološki centar): crteži prizemlja ... IV sprata i unutrašnji graf.

Upotreba (iz korena projekta):
    tools/raspored/.venv/Scripts/python tools/zgrade/build_itc.py

Pravi res/drawable/floor_plan_itc_{0..4}.xml i assets/itc.json (isti format kao nb.json).

Izvor: fotografije evakuacionih planova sva 5 nivoa (teren 09.10.2026, teren/izveštaj7/IMG_20261009_1105*..1110*, van gita).
Spoljni zid plana (0, 0, 344, 148) je OSM obris ITC-a (way 250277317) u zajedničkom sistemu (px plana NB, 1 px = M_PER_PX):
34,9 m zapad-istok x 15,0 m sever-jug. Zidovi sa fotografija su preneti srazmerno (spoljni zid fotografije -> WALL);
fotografije su malo iskošene, pregrade su tačne na ~0,5 m.

Orijentacija: gore sever, levo zapad, dole jug (strana ka Amfiteatrima). Tako vise planovi I-III sprata (jezgro sa liftom,
stepeništem i toaletima dole, uz južni zid) - kao F-blok, stepenište je dole. Plan prizemlja visi okrenut za 180° (glavni
izlaz dole na fotografiji = severni zid, ka OSM ulazu) i preračunat je. Zajednički sistem je ovaj zarotiran za 90° u smeru
kazaljke (to_shared), pa je rotacija smeštaja rotacija NB + 90° (build_campus.py, itc_placement).

Prizemlje: glavni ulaz na sredini severnog zida (portir u holu), dve učionice na istoku, hodnik sa 4 sobe na zapadu,
jezgro na jugu. Južno od zgrade je deo ka Amfiteatrima (u OSM-u spojni deo ITC-AMF): KLUB i uzan prolaz (na planu
"čajna kuhinja" je natpis pored njega) - prolaz do Amfiteatara ide tuda (PRETPOSTAVKA: na planu ITC-a se vidi samo
početak). I i II sprat: hodnik po sredini, 5 soba severno + 2 u istočnoj koloni, 2 sobe jugozapadno, jezgro, soba
jugoistočno. III: 4 sobe severno + tehnička (kos zid), AMFITEATAR na istoku (korisnik: "ITCA1 je veliki amfiteatar na
trećem spratu"), 3 sobe jugozapadno. IV: samo jezgro, učionica i mašinska prostorija lifta (lift ide do III), severno
terasa, ostalo krov (šrafirano).

Oznake sala NISU na planovima. U rasporedu: ITCA1 (amfiteatar III - korisnik), ITC03, ITC04, ITCS-01, ITCS-03, ITCS-RC.
Do 09.11.2026 PRETPOSTAVKA (teren 09.10.2026, korisnik: "ITC po pretpostavci"): ITC03 i ITC04 = dve učionice prizemlja,
ITCS-01 = velika soba I sprata (istočna kolona, sever), ITCS-03 = soba III sprata kod stepeništa, ITCS-RC = učionica IV sprata.
Teren 09.11.2026: korisnik je na stranici "ITC prostorije" obeležio oznake sa vrata (001-004; 101-110, 201-210 - sever 01-05,
istočna kolona 06/07, jug 08 desno ... 10 levo; 301-304, 306-308, ITCA1; 401) - sale su "ITC 101" (brojevi se ponavljaju u NB i
Kuli), na planu natpis bez "ITC ". Sobe na mestima ITCS-01/03/RC su 106, 303, 401, pa ITCS-* nisu ucrtane (korisnik: verovatno
suteren, nije na planovima - ruta do zgrade). ITC03 -> "ITC 003", ITC04 -> "ITC 004" (korisnik: "Pretpostavljam da su 003 i
004 neke od učionica koje mi trebaju") - aliasi u aplikaciji (Destinations.ROOM_ALIASES).

Suteren (teren 10.11.2026, teren/izveštaj39/IMG_20261110_114249_1.jpg - evakuacioni plan suterena, orijentacija kao I-III; korisnik
je na kopiji te slike (IMG_20261110_114456.jpg) upisao S03, RC i S01, i potvrdio ITC03/ITC04 = 003/004): ITCS-03 velika učionica na
zapadu (sever), ITCS-RC i ITCS-01 dve učionice na istoku (iste kao 003/004 u prizemlju, isto mesto vrata), kabineti 1-3 uz zapadni
hodnik, hol, isto jezgro (lift ide i na -1). Zapadnim hodnikom se izlazi na južni zid ("IZLAZ", evakuacioni put ka kružnom platou)
- crta se, ali nije vezan za kampus (pravilo: ne koristiti evakuacione izlaze). Zidovi su očitani sa ispravljene fotografije
(homografija po 4 spoljna ugla); sredina plana pomerena +3 px da se jezgro poklopi sa ostalim spratovima.
"""

import argparse

from common import TOALET, Flights, R, build_graph, rect_poly, write_all

VX, VY, VW, VH = VIEWPORT = (-15, -30, 374, 257)
WALL = (0, 0, 344, 148)  # OSM obris (34,9 x 15,0 m)
BUILDING = "ITC"
FLOORS = [-1, 0, 1, 2, 3, 4]

# Jezgro (isto na svim spratovima; na fotografijama do ~0,3 m razlike).
LIFT_RECT = (122, 100, 140, 118)
STAIRS_RECT = (142, 100, 176, 148)
# Stepenište sa dva kraka (evakuacioni planovi suterena i III sprata; teren 30.11.2026): od hola (sever) zapadni krak naviše i
# istočni krak naniže, oba ka međupodestu uz južni zid. Penje se zapadnim krakom na jug, okret ulevo preko međupodesta, pa
# istočnim krakom na sever - stiže se na vrh istočnog kraka sprata iznad (snimak 30.11.: azimut 178 -> 89 -> 339° pri penjanju
# −1 -> P, 180 -> 280 -> 20° pri silasku P -> −1). Krakovi 3,3 m sa ~11 gazišta (suteren: 11 linija), međupodest 1,5 m.
# Do 30.11.2026 pravougaonik bez krakova - korisnik: "promenio se sprat, ali se nije tačka kretala po stepenicama".
STAIR_UP_FOOT = (150, 99)  # dno zapadnog kraka (naviše), u holu
STAIR_DOWN_FOOT = (168, 99)  # dno istočnog kraka (naniže)
# Između krakova razmak 0,2 m kao na ostalim zgradama (F-blok) - korisnik (teren 01.12.2026): "Krak naviše je sa desne strane.
# Možda treba nacrtati neku liniju između krakova" (crtež je bio jedno široko stepenište). Krak naviše je zapadni - desno kad
# se iz hola gleda ka stepeništu; snimak 01.12. to potvrđuje (penjanje P -> III: jug, okret ulevo, sever; silazak: okret udesno).
FLIGHTS = Flights(up=(142, 100, 158, 133, 11), down=(160, 100, 176, 133, 11), landing=(142, 133, 176, 148),
                  path=[STAIR_UP_FOOT, (150, 141), (168, 141), STAIR_DOWN_FOOT], floor_landing=True)
# Hol ispred stepeništa: oba dna kraka se kače pravo naviše (pod pravim uglom), raskrsnica sa putem ka holu u (159, 97).
STAIR_HALL = [(150, 97), (159, 97), (168, 97)]
# Hol istočno od stepeništa (pred toaletima, otvoren ka hodniku): I-III do hodnika pravo naviše na x 186 (vrata prvog toaleta),
# P i suteren do prolaza desno od stepeništa (x 182). Teren 01.12.2026 (ITC III, sa stepeništa ka ITCA1): bez toga su vrata
# toaleta bila kosa ivica sa kraja hola (168, 97), tačka posle izlaska sa kraka je ostala na njima dok je korisnik išao ka
# hodniku i u ITCA1 (1,8 m od vrha kraka - zato kasnije ni silazak nije počeo), a ruta je vodila nazad do (159, 97).
HALL_EAST_UPPER = [(168, 97), (186, 97), (186, 77)]
HALL_EAST_LOWER = [(168, 97), (182, 97)]
CORRIDOR = (62, 92)  # hodnik I-III (y)
ENTRANCE = (144, 0)  # glavni ulaz, prizemlje, sever
PASSAGE_AMF = (168, 212)  # kraj prolaza ka Amfiteatrima (južni zid spojnog dela)
CAMPUS_LINKS = [("K-U-ITC-1", "ITC-0-ULAZ"), ("K-P-ITC-AMF", "ITC-0-PROLAZ-AMF")]


def to_shared(p):
    """Tačka plana ITC-a -> zajednički sistem NB/AMF/Kule (desno sever, dole istok)."""
    return (1044 - p[1], p[0] - 149)


def core(floor, toilets=True):
    """Lift (-1 - III), stepenište, toaleti (dva, vrata ka holu) i ostava ispod lifta."""
    lifts = [("L", LIFT_RECT, (131, 99))] if floor <= 3 else []
    rooms = [R(122, 140, 118, 148)]
    if toilets:
        rooms += [R(178, 201, 101, 148, amenity=TOALET, door=(186, 101)),
                  R(201, 226, 101, 148, amenity=TOALET, door=(219, 101))]
    # Suteren: ispod nema ničega (krak naniže se ne crta); IV: nema kraka naviše.
    flights = {**FLIGHTS, "draw_down": floor > FLOORS[0], "draw_up": floor < FLOORS[-1]}
    return {"lifts": lifts, "stairs": [("S", STAIRS_RECT, STAIR_UP_FOOT)], "flights": {"S": flights}, "hall": STAIR_HALL,
            "core_rooms": rooms}


def floor_m1():
    """Suteren (teren 10.11.2026)."""
    c = core(-1, toilets=False)
    return {
        "title": "Suteren",
        "paths": [
            [(66, 75), (229, 75)],  # zapadni hodnik i hol
            [(66, 75), (66, 146)],  # zapadni hodnik ka izlazu na jugu
            [(159, 75), (159, 97)],  # ka stepeništu
            [(182, 75), (182, 134)],  # prolaz desno od stepeništa (toaleti)
            c["hall"],
            HALL_EAST_LOWER,
        ],
        "corridors": [
            [(59, 60), (117, 60), (117, 45), (160, 45), (160, 56), (193, 56), (193, 45), (231, 45), (231, 88), (189, 88),
             (189, 148), (176, 148), (176, 100), (117, 100), (117, 89), (73, 89), (73, 148), (59, 148)],
        ],
        "entrances": [(59, 148, 73, 156)],  # "IZLAZ" (evakuacioni put) - nije vezan za kampus
        "rooms": [
            # Zapad: velika učionica (korisnik: S03) i soba ispod nje (na planu iza tanke pregrade), kabineti 2 i 1 (sever), 3 (jug).
            R(0, 59, 0, 89, "ITCS-03", door=(59, 75)), R(0, 59, 89, 148, door=(59, 107)),
            R(59, 86, 0, 60, door=(76, 60)), R(86, 117, 0, 60, door=(97, 60)), R(73, 117, 89, 148, door=(87, 89)),
            # Sever, uz hol: dve sobe i uzana između.
            R(117, 160, 0, 45, door=(155, 45)), R(160, 176, 0, 56), R(176, 231, 0, 45, door=(197, 45)),
            # Istok: dve učionice kao 003/004 u prizemlju (korisnik: RC sever, S01 jug).
            R(231, 344, 0, 75, "ITCS-RC", door=(231, 66)), R(231, 344, 75, 148, "ITCS-01", door=(231, 84)),
            *c["core_rooms"],
            R(189, 218, 88, 121, door=(189, 98)),
            R(189, 218, 121, 148, amenity=TOALET, door=(189, 134)),
            R(218, 231, 88, 148, amenity=TOALET, door=(224, 88)),
        ],
        "stairs": c["stairs"],
        "flights": c["flights"],
        "lifts": c["lifts"],
    }


def floor_0():
    c = core(0, toilets=False)
    return {
        "title": "Prizemlje",
        "outline": [rect_poly(*WALL), [(101, 148), (189, 148), (189, 161), (177, 161), (177, 212), (101, 212)]],
        "paths": [
            [(2, 75), (229, 75)],  # hodnik na zapadu i hol
            # Od glavnog ulaza predvorjem pravo do hola ispred lifta i stepeništa (otvoren prostor x 117-176 do y 100). Replay 30.11.2026
            # (posle pomeranja ulaza kampusa na vrata sa plana, 01.12.): korisnik pravo ka stepeništu, slobodna pozicija malo
            # jugozapadno - tačka je skrenula u zapadni hodnik, pa je "propušteno skretanje" posle 5 m izabralo dugi ogranak na x 182
            # (kratki ka holu na x 159 je samo 2,2 m) i odvelo je u prolaz ka Amfiteatrima umesto niz stepenište.
            [(144, 2), (144, 75), (144, 97), (150, 97)],
            [(159, 75), (159, 97)],  # ka stepeništu
            [(182, 75), (182, 155), (168, 155), (168, 210)],  # ka klubu i prolazu u Amfiteatre
            c["hall"],
            HALL_EAST_LOWER,
        ],
        "corridors": [
            [(0, 61), (117, 61), (117, 0), (231, 0), (231, 89), (189, 89), (189, 161), (177, 161), (177, 212),
             (159, 212), (159, 148), (176, 148), (176, 100), (117, 100), (117, 89), (0, 89)],
        ],
        "entrances": [(128, -22, 160, 0), (159, 205, 177, 212)],
        "steps": [(128, -22, 160, -8)],  # spoljne stepenice glavnog ulaza
        "rooms": [
            # Zapad: hodnik sa po dve sobe (sever 001, 002 - teren 09.11.2026; južne bez oznake).
            R(0, 73, 0, 61, "ITC 001", door=(31, 61)), R(73, 117, 0, 61, "ITC 002", door=(89, 61)),
            R(0, 59, 89, 148, door=(31, 89)), R(59, 117, 89, 148, door=(89, 89)),
            # Istok: dve učionice, vrata ka holu - 003 i 004 (teren 09.11.2026).
            R(231, 344, 0, 75, "ITC 003", door=(231, 66)), R(231, 344, 75, 148, "ITC 004", door=(231, 84)),
            R(158, 189, 26, 56),  # portir
            *c["core_rooms"],
            R(189, 231, 103, 125, amenity=TOALET, door=(189, 114)),
            R(189, 231, 125, 148, amenity=TOALET, door=(189, 136)),
            R(101, 159, 148, 212, door=(159, 158)),  # klub
        ],
        "stairs": c["stairs"],
        "flights": c["flights"],
        "lifts": c["lifts"],
        "points": [("ULAZ", ENTRANCE, "ULAZ"), ("PROLAZ-AMF", PASSAGE_AMF, "PROLAZ")],
    }


def typical(floor):
    """I i II sprat (isti plan)."""
    c = core(floor)
    y0, y1 = CORRIDOR

    def room(x0, x1, ry0, ry1, door, n):
        return R(x0, x1, ry0, ry1, f"ITC {floor}{n:02d}", door=door)

    # Oznake sa vrata (teren 09.11.2026): sever 01-05 od zapada, istočna kolona 06 (sever) i 07, jug 08 (istok), 09, 10 (zapad).
    return {
        "title": f"{'I' * floor} sprat",
        "paths": [[(2, 77), (283, 77)], [(159, 77), (159, 97)], c["hall"], HALL_EAST_UPPER],
        "corridors": [[(0, y0), (285, y0), (285, y1), (226, y1), (226, 101), (116, 101), (116, y1), (0, y1)]],
        "rooms": [
            *[room(a, b, 0, y0, (d, y0), n) for n, (a, b, d) in enumerate(
                ((0, 58, 27), (58, 116, 87), (116, 172, 157), (172, 230, 195), (230, 285, 258)), start=1)],
            room(285, 344, 0, 73, (285, 68), 6), room(285, 344, 75, 148, (285, 85), 7),
            room(0, 60, y1, 148, (32, y1), 10), room(60, 116, y1, 148, (89, y1), 9), room(226, 285, y1, 148, (258, y1), 8),
            *c["core_rooms"],
        ],
        "stairs": c["stairs"],
        "flights": c["flights"],
        "lifts": c["lifts"],
    }


def floor_3():
    c = core(3)
    y0, y1 = 61, CORRIDOR[1]
    amph = R(238, 344, 0, 148, "ITCA1", door=(238, 77))
    amph["poly"] = [(274, 0), (344, 0), (344, 148), (238, 148), (238, 59)]
    tech = R(232, 274, 0, 59)
    tech["poly"] = [(232, 0), (274, 0), (232, 59)]
    return {
        "title": "III sprat",
        "paths": [[(2, 77), (236, 77)], [(159, 77), (159, 97)], c["hall"], HALL_EAST_UPPER],
        "corridors": [[(0, y0), (232, y0), (238, 59), (238, y1), (226, y1), (226, 101), (116, 101), (116, y1), (0, y1)]],
        "rooms": [
            # Oznake sa vrata (teren 09.11.2026): sever 301-304 od zapada, jug 308 (zapad), 307, 306.
            R(0, 60, 0, y0, "ITC 301", door=(32, y0)), R(60, 114, 0, y0, "ITC 302", door=(89, y0)),
            R(114, 174, 0, y0, "ITC 303", door=(150, y0)), R(174, 232, 0, y0, "ITC 304", door=(186, y0)),
            tech, amph,
            R(0, 60, y1, 148, "ITC 308", door=(31, y1)), R(60, 90, y1, 148, "ITC 307", door=(86, y1)),
            R(90, 116, y1, 148, "ITC 306", door=(94, y1)),
            R(226, 238, y1, 148),
            *c["core_rooms"],
        ],
        "stairs": c["stairs"],
        "flights": c["flights"],
        "lifts": c["lifts"],
    }


def floor_4():
    c = core(4, toilets=False)
    return {
        "title": "IV sprat",
        "roof": rect_poly(*WALL),
        "outline": [[(112, 54), (237, 54), (237, 148), (112, 148)]],
        "voids": [(0, 0, 112, 148), (237, 0, 344, 148)],  # krov (šrafirano na planu)
        "paths": [[(159, 97), (159, 77), (179, 77)], c["hall"]],
        "corridors": [[(142, 54), (181, 54), (181, 100), (142, 100)]],
        "rooms": [
            R(112, 142, 58, 95),  # mašinska prostorija lifta
            R(181, 237, 54, 144, "ITC 401", door=(181, 80)),  # učionica (teren 09.11.2026: 401)
            R(112, 123, 125, 148),  # tehnička
            R(112, 142, 95, 125),
        ],
        "stairs": c["stairs"],
        "flights": c["flights"],
    }


PLANS = {-1: floor_m1(), 0: floor_0(), 1: typical(1), 2: typical(2), 3: floor_3(), 4: floor_4()}


def build():
    return build_graph(BUILDING, PLANS, stairs={"S": FLOORS}, lifts={"L": [-1, 0, 1, 2, 3]})


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.parse_args()
    g = build()
    write_all(g, PLANS, VIEWPORT, WALL, "ITC", "build_itc.py", "floor_plan_itc", "ITC-0-ULAZ", CAMPUS_LINKS,
              source="fotografija evakuacionih planova (teren 09.10.2026)")


if __name__ == "__main__":
    main()
