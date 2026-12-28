"""车模控件、10011 车身字和仪表告警灯的联调回归。"""

import struct
import unittest

from core.state_machine import ClusterStateMachine
from profiles.f510s import F510SVehicleModel


class CarBodyTest(unittest.TestCase):
    def setUp(self):
        self.vehicle = F510SVehicleModel()
        self.sim = ClusterStateMachine(self.vehicle)

    def wire_word(self):
        payload = self.sim.build_vehicle_payload(flags=1)
        self.assertEqual(len(payload), 16 + 112 + 56)
        return struct.unpack_from("<H", payload, 16 + 0x10)[0]

    def test_independent_bits_and_return_to_zero(self):
        expected = {
            "front_left": 0x01, "front_right": 0x02, "rear_left": 0x04, "rear_right": 0x08,
            "tail": 0x20, "low_beam": 0x40, "high_beam": 0x80,
            "turn_left": 0x100, "turn_right": 0x200, "position": 0x400,
            "rear_fog": 0x1000, "brake": 0x2000, "reverse": 0x8000,
        }
        self.assertEqual({part["key"] for part in self.vehicle.body_catalog()}, set(expected))
        initial = self.vehicle.get_lamp_words()
        for key, mask in expected.items():
            with self.subTest(key=key):
                self.sim.update_vehicle_fields({"car_body": {key: True}})
                self.assertEqual(self.wire_word(), mask)
                self.assertEqual(self.vehicle.get_lamp_words(), initial)
                self.sim.update_vehicle_fields({"car_body": {key: False}})
                self.assertEqual(self.wire_word(), 0)

    def test_follow_mode_maps_lamps_to_body_bits(self):
        for key, mask in {
            "low_beam": 0x40, "high_beam": 0x80, "turn_left": 0x100, "turn_right": 0x200,
            "trunk_open": 0x20, "side_marker": 0x400, "rear_fog": 0x1000,
        }.items():
            with self.subTest(key=key):
                self.sim.update_vehicle_fields({"lamps": {key: True}})
                self.assertEqual(self.wire_word(), mask)
                self.sim.update_vehicle_fields({"lamps": {key: False}})
        self.sim.update_vehicle_fields({"gear": "R", "lamps": {"brake_system": True}})
        self.assertEqual(self.wire_word(), 0)

    def test_manual_combinations_and_reset_to_follow(self):
        self.sim.update_vehicle_fields({"lamps": {"low_beam": True}})
        self.sim.update_vehicle_fields({"car_body": {"tail": True, "brake": True}})
        self.sim.update_vehicle_fields({"car_body": {"front_left": True, "turn_left": True}})
        self.sim.update_vehicle_fields({"lamps": {"low_beam": False, "turn_right": True}})
        self.assertEqual(self.wire_word(), 0x2161)
        self.assertEqual(self.sim.snapshot_dict()["vehicle"]["car_body_word"], "0x2161")
        self.sim.update_vehicle_fields({"car_body": None})
        self.assertFalse(self.vehicle.to_dict()["car_body_manual"])
        self.assertEqual(self.wire_word(), 0x200)

    def test_invalid_controls_do_not_partially_update_body(self):
        for bad in ({"tail": "off"}, {"tail": True, "bogus": False}, []):
            with self.assertRaises(ValueError):
                self.sim.update_vehicle_fields({"car_body": bad})
            self.assertIsNone(self.vehicle.car_body)


if __name__ == "__main__":
    unittest.main()
