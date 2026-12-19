"""Connects to a SlimDash Satellite ESPHome server like Home Assistant does, and checks it.

Lists the device and its entities, prints their states, subscribes to logs.
With --commands (demo server), sends one command to each controllable entity and checks the echoed state.

Usage: python tools/test_client.py HOST PORT [BASE64_KEY] [--commands]
Requires: pip install aioesphomeapi
"""
import asyncio
import sys

from aioesphomeapi import (APIClient, ButtonInfo, LogLevel, NumberInfo, SelectInfo,
                           SwitchInfo, TextInfo)


async def main(host: str, port: int, key: str | None, commands: bool) -> int:
    client = APIClient(host, port, password=None, noise_psk=key, client_info="slimdash-test")
    await client.connect(login=True)
    info = await client.device_info()
    print(f"device: name={info.name} mac={info.mac_address} manufacturer={info.manufacturer} "
          f"model={info.model} project={info.project_name} {info.project_version} esphome={info.esphome_version}")
    entities, _services = await client.list_entities_services()
    by_key = {e.key: e for e in entities}
    for e in entities:
        extra = getattr(e, "options", None) or ""
        print(f"entity: {type(e).__name__:<17} {e.object_id:<12} {e.name!r} "
              f"cat={e.entity_category} {extra}")

    states: dict[int, object] = {}
    changed = asyncio.Event()

    def on_state(state):
        states[state.key] = getattr(state, "state", None)
        if getattr(state, "missing_state", False):
            states[state.key] = "<unknown>"
        changed.set()

    logs: list[str] = []
    client.subscribe_states(on_state)
    client.subscribe_logs(lambda m: logs.append(m.message.decode()), log_level=LogLevel.LOG_LEVEL_DEBUG)
    await asyncio.sleep(1)
    for k, v in states.items():
        print(f"state: {by_key[k].object_id:<12} = {v!r}")

    failures = 0
    if commands:
        async def expect(entity, value, send):
            nonlocal failures
            send()
            for _ in range(20):
                await asyncio.sleep(0.1)
                if states.get(entity.key) == value:
                    print(f"command OK: {entity.object_id} -> {value!r}")
                    return
            failures += 1
            print(f"command FAILED: {entity.object_id} expected {value!r}, got {states.get(entity.key)!r}")

        for e in entities:
            if isinstance(e, SwitchInfo):
                await expect(e, False, lambda: client.switch_command(e.key, False))
            elif isinstance(e, SelectInfo):
                await expect(e, e.options[-1], lambda: client.select_command(e.key, e.options[-1]))
            elif isinstance(e, TextInfo):
                await expect(e, "http://example/x", lambda: client.text_command(e.key, "http://example/x"))
            elif isinstance(e, NumberInfo):
                await expect(e, 150.0, lambda: client.number_command(e.key, 150.0))
        presses = next((e for e in entities if e.object_id == "presses"), None)
        button = next((e for e in entities if isinstance(e, ButtonInfo)), None)
        if presses and button:
            await expect(presses, 1.0, lambda: client.button_command(button.key))
    await asyncio.sleep(0.5)
    print(f"logs received: {len(logs)}" + (f" (last: {logs[-1]})" if logs else ""))
    await client.disconnect()
    print("OK" if failures == 0 else f"FAILED ({failures})")
    return 1 if failures else 0


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    h, p = args[0], int(args[1])
    k = args[2] if len(args) > 2 else None
    sys.exit(asyncio.run(main(h, p, k, "--commands" in sys.argv)))
