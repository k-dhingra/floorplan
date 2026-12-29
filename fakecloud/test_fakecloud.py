"""Checks the fake cloud with the real deebot-client library, which was written against real robots.

    python -m pip install deebot-client && python fakecloud/test_fakecloud.py
"""
import asyncio, sys, time, unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import aiohttp
from deebot_client import events as E
from deebot_client.api_client import ApiClient
from deebot_client.authentication import Authenticator, create_rest_config
from deebot_client.commands.json import SetBorderSpin
from deebot_client.commands.json.clean import CleanArea
from deebot_client.device import Device
from deebot_client.exceptions import DeviceVerificationRequiredError, InvalidAuthenticationError
from deebot_client.models import CleanMode
from deebot_client.mqtt_client import MqttClient, create_mqtt_config
from deebot_client.util import md5
import server

if sys.platform == "win32": asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())


class RealClient(unittest.IsolatedAsyncioTestCase):
    async def test_everything(self):
        cloud, servers = server.start(18007, 11883, 18009)
        async with aiohttp.ClientSession() as web:
            rest = create_rest_config(web, device_id="phone1", alpha_2_country="AU", override_rest_url="http://127.0.0.1:18007")
            with self.assertRaises(InvalidAuthenticationError): await Authenticator(rest, server.EMAIL, md5("wrong")).authenticate()
            auth = Authenticator(rest, server.EMAIL, md5(server.PASSWORD))
            with self.assertRaises(DeviceVerificationRequiredError): await auth.authenticate()
            await auth.request_device_verification_code()
            await auth.verify_device(server.CODE)
            found = await ApiClient(auth).get_devices()
            self.assertEqual({"p1jij8", "vi829v"}, {d.api["class"] for d in found.mqtt})
            mqtt = MqttClient(create_mqtt_config(device_id="phone1", country="AU", override_mqtt_url="mqtt://127.0.0.1:11883"), auth)
            await mqtt.connect()
            for info in found.mqtt:
                bot, got = Device(info, auth), {}
                await bot.initialize(mqtt)
                async def listen(event, got=got): got[type(event)] = event
                wanted = [E.BatteryEvent, E.StateEvent, E.RoomsEvent, E.FanSpeedEvent, E.TotalStatsEvent, E.NetworkInfoEvent, E.ErrorEvent, E.map.MapChangedEvent, E.CleanLogEvent, E.VolumeEvent]
                for event in wanted: bot.events.subscribe(event, listen)
                for _ in range(80):
                    await asyncio.sleep(.1)
                    if all(e in got for e in wanted): break
                self.assertEqual([], [e.__name__ for e in wanted if e not in got], info.api["class"])
                home = cloud.bots[info.api["did"]].home
                self.assertEqual({r[0] for r in home.rooms.values()}, {r.name for r in got[E.RoomsEvent].rooms})
                await asyncio.sleep(1.5)
                svg = bot.map.get_svg_map()
                self.assertIn("<image", svg)
                out = Path(__file__).parent.parent / "artifacts"; out.mkdir(exist_ok=True)
                (out / f"reference-{info.api['class']}.svg").write_text(svg, encoding="utf-8")
                await bot.execute_command(CleanArea(CleanMode.SPOT_AREA, [1], 1))
                for _ in range(50):
                    await asyncio.sleep(.1)
                    if got[E.StateEvent].state.name == "CLEANING": break
                self.assertEqual("CLEANING", got[E.StateEvent].state.name, info.api["class"])
                await bot.teardown()
            await mqtt.disconnect(); await auth.teardown()
        for s in servers: s.shutdown()


if __name__ == "__main__": unittest.main()
