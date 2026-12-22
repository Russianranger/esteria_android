"""The robot player's part of the Android server test, run by the installed app inside its server runtime.

The app has started the database (and for ``play`` both servers); this logs in with the profile's own account.
Prints one JSON object; never credentials.
"""
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from tools import robot_player as robot, server_robot_test as device  # noqa: E402

if sys.argv[1] == 'play':
    intent = json.loads((device.STATE / 'accounts/local-player.json').read_text())
    result = robot.play(intent, device.NAME, create='--create' in sys.argv)
else:
    result = device.add_stand_ins(device.query)
print(json.dumps(result, sort_keys=True))
