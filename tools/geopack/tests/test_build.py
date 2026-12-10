"""Runs `build.py` on a tiny hand-written OSM file, so a pyosmium or shapely update that
breaks the build fails here rather than at the next real `make geo-build`.

`build_entities` deliberately skips any object that raises (a broken multipolygon in a
real extract mustn't stop the build), so a library change that broke every area would
still "succeed" with fewer entities. Hence the exact expectations: every object below
must come out, with the geometry and area the libraries should give it.

Needs requirements.txt installed. Run from tools/geopack:
    python -m unittest discover -s tests
"""

from __future__ import annotations

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import build  # noqa: E402
import packfmt as pf  # noqa: E402
import reference  # noqa: E402

# A 0.01° square at 45°N (the admin boundary, as a relation), a 0.002° lake inside it
# (a closed way), a three-node ridge (an open way), a village that is also the
# boundary's label node, and a peak.
OSM = """<?xml version='1.0' encoding='UTF-8'?>
<osm version="0.6" generator="test_build.py">
  <node id="1" version="1" lat="45.005" lon="5.005"><tag k="place" v="village"/><tag k="name" v="Testville"/></node>
  <node id="2" version="1" lat="45.008" lon="5.002"><tag k="natural" v="peak"/><tag k="name" v="Mont Test"/></node>
  <node id="11" version="1" lat="45.000" lon="5.000"/>
  <node id="12" version="1" lat="45.000" lon="5.010"/>
  <node id="13" version="1" lat="45.010" lon="5.010"/>
  <node id="14" version="1" lat="45.010" lon="5.000"/>
  <node id="21" version="1" lat="45.002" lon="5.002"/>
  <node id="22" version="1" lat="45.002" lon="5.004"/>
  <node id="23" version="1" lat="45.004" lon="5.004"/>
  <node id="24" version="1" lat="45.004" lon="5.002"/>
  <node id="31" version="1" lat="45.001" lon="5.006"/>
  <node id="32" version="1" lat="45.005" lon="5.007"/>
  <node id="33" version="1" lat="45.009" lon="5.006"/>
  <way id="100" version="1"><nd ref="11"/><nd ref="12"/><nd ref="13"/><nd ref="14"/><nd ref="11"/></way>
  <way id="101" version="1"><nd ref="21"/><nd ref="22"/><nd ref="23"/><nd ref="24"/><nd ref="21"/>
    <tag k="natural" v="water"/><tag k="name" v="Lac Test"/></way>
  <way id="102" version="1"><nd ref="31"/><nd ref="32"/><nd ref="33"/>
    <tag k="natural" v="ridge"/><tag k="name" v="Crête Test"/></way>
  <relation id="10" version="1">
    <member type="way" ref="100" role="outer"/>
    <member type="node" ref="1" role="label"/>
    <tag k="type" v="boundary"/><tag k="boundary" v="administrative"/>
    <tag k="admin_level" v="8"/><tag k="name" v="Commune Test"/>
  </relation>
</osm>
"""

M_PER_DEG = build.METRES_PER_DEG


class BuildTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        path = os.path.join(cls.tmp.name, "tiny.osm")
        with open(path, "w", encoding="utf-8") as f:
            f.write(OSM)
        cls.ents = {(e.layer, e.otype, e.oid): e for e in build.build_entities(path)}

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def assertArea(self, got: int, lat_deg: float, lon_deg: float, lat0: float):
        want = (lat_deg * M_PER_DEG) * (lon_deg * M_PER_DEG * build.math.cos(build.math.radians(lat0)))
        self.assertAlmostEqual(got / want, 1.0, delta=0.01, msg=f"area {got} m², expected ~{want:.0f}")

    def test_exactly_the_expected_entities(self):
        self.assertEqual(sorted(self.ents), [
            (pf.ADMIN, "r", 10),
            (pf.PLACE, "n", 1),
            (pf.FEATURE, "n", 2),
            (pf.FEATURE, "w", 101),
            (pf.FEATURE, "w", 102),
        ])

    def test_points(self):
        village = self.ents[(pf.PLACE, "n", 1)]
        self.assertEqual((village.name, village.kind, village.geom_type), ("Testville", pf.PLACE_KINDS["village"], pf.POINT))
        self.assertEqual(village.parts, [[(45_005_000, 5_005_000)]])
        peak = self.ents[(pf.FEATURE, "n", 2)]
        self.assertEqual((peak.kind, peak.parts), (pf.FEATURE_KINDS["peak"], [[(45_008_000, 5_002_000)]]))

    def test_relation_area(self):
        admin = self.ents[(pf.ADMIN, "r", 10)]
        self.assertEqual((admin.name, admin.level, admin.label, admin.geom_type),
                         ("Commune Test", 8, 1, pf.POLYGONS))
        self.assertEqual(len(admin.parts), 1)
        self.assertEqual(sorted(admin.parts[0]),
                         [(45_000_000, 5_000_000), (45_000_000, 5_010_000), (45_010_000, 5_000_000), (45_010_000, 5_010_000)])
        self.assertArea(admin.area, 0.01, 0.01, 45.005)

    def test_way_area(self):
        lake = self.ents[(pf.FEATURE, "w", 101)]
        self.assertEqual((lake.name, lake.kind, lake.geom_type), ("Lac Test", pf.FEATURE_KINDS["water"], pf.POLYGONS))
        self.assertEqual(len(lake.parts), 1)
        self.assertEqual(len(lake.parts[0]), 4)
        self.assertArea(lake.area, 0.002, 0.002, 45.003)

    def test_open_way(self):
        ridge = self.ents[(pf.FEATURE, "w", 102)]
        self.assertEqual((ridge.name, ridge.kind, ridge.geom_type), ("Crête Test", pf.FEATURE_KINDS["ridge"], pf.LINES))
        # The middle node is ~80 m off the straight line, well over the 15 m tolerance.
        self.assertEqual(ridge.parts, [[(45_001_000, 5_006_000), (45_005_000, 5_007_000), (45_009_000, 5_006_000)]])

    def test_pack_round_trips(self):
        data = pf.encode(list(self.ents.values()), "test", "tiny")
        pack = reference.read_pack(data)
        self.assertEqual((pack.set, pack.name), ("test", "tiny"))
        self.assertEqual(sorted(e.key for e in pack.entities), sorted(self.ents))


if __name__ == "__main__":
    unittest.main()
