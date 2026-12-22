import hashlib
import hmac
import struct
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import robot_player as robot  # noqa: E402


class RobotPlayerTests(unittest.TestCase):
    def test_header_cipher_matches_published_rc4_vectors_after_the_drop(self):
        # RFC 6229, 128-bit key 0102…10, offset 1024.
        cipher = robot.Rc4(bytes(range(1, 17)))
        self.assertEqual(cipher.crypt(bytes(16)).hex(), 'bdf0324e6083dcc6d3cedd3ca8c53c16')

    def test_packed_guids_and_the_character_list(self):
        self.assertEqual(robot.packed_guid(0), b'\0')
        self.assertEqual(robot.packed_guid(0x0100000000000201), bytes([0b10000011, 0x01, 0x02, 0x01]))
        body = bytes([2]) + struct.pack('<Q', 7) + b'Other\0' + bytes(40) + struct.pack('<Q', 0x1234) + b'Robotest\0' + bytes(250)
        self.assertEqual(robot.find_character(body, 'Robotest'), 0x1234)
        self.assertIsNone(robot.find_character(body, 'Nobody'))

    def test_system_messages_are_read_and_other_chat_is_not(self):
        world = robot.World.__new__(robot.World); world.system, world.unparsed = [], 0
        text = b'AzerothCore rev. 0123456789ab'
        world.remember_system_message(b'\0' + struct.pack('<iQIQI', 0, 0, 0, 0, len(text) + 1) + text + b'\0\0')
        world.remember_system_message(b'\1' + bytes(40))
        self.assertEqual((world.system, world.unparsed), (['AzerothCore rev. 0123456789ab'], 1))

    def test_both_directions_have_their_own_key(self):
        session = bytes(range(40))
        client = robot.Rc4(hmac.new(robot.CLIENT_KEY, session, hashlib.sha1).digest())
        server = robot.Rc4(hmac.new(robot.SERVER_KEY, session, hashlib.sha1).digest())
        self.assertNotEqual(client.crypt(bytes(6)), server.crypt(bytes(6)))


if __name__ == '__main__':
    unittest.main()
