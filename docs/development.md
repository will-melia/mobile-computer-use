# Development

[← Back to the README](../README.md)

## The code
- `app/`: `PhoneTools` (the tools), `PhoneReader` and `Screen` (what Claude sees), `Rules` and `Intents` (what it may
  not do), `Spotify`, `PhoneServer`, `HttpServer` and `Mcp` (the server), `Pairing`, `PhoneService` (ties it together).
- Talk: `Realtime` (the conversation), `Voice` (connects it to the network, sound and tools), `VoiceAudio`, `Bubble`, and `Talk`
  (the icon, the tile and the notification).
- `scripts/phone_bridge.py`: the Mac side.
- Tests, no phone needed: `./gradlew :app:testDebugUnitTest` and `uv run tests/test_bridge.py`.
- `evals/`: tasks for the real phone, see [Evals](#evals-which-steps-are-wasted).
- Keep `targetSdk` at 36: from 37 Android refuses connections from the local network until the user grants a permission.

## Evals: which steps are wasted?
`python3 evals/run.py` lets Sonnet do the tasks in `evals/tasks.json` (5 websites, 5 in apps) on the phone, with only the phone
tools. Then Opus reads the step logs and marks every step as needed or wasted, and why. Unlock the phone first and leave
it alone meanwhile. It uses your Claude login; `--help` lists the options, such as other models or single tasks.
`tap_sensitive` is left out, so it cannot buy, send or delete. The result is in `evals/runs/<time>/report.md`, not in git
because it holds what was on the screen. One run is a sample: repeat it before trusting a small difference.

## Changing the app (real phone)
1. Phone: Settings > About phone > tap *Build number* 7x > Developer options > enable **USB debugging** (and **Wireless debugging** if you want no cable).
2. Plug in via USB and accept the "Allow USB debugging" prompt.
3. `./scripts/phone.sh`  mirror the phone on the Mac (scrcpy)
4. `./scripts/run.sh`    build + install + launch on the phone
5. `./scripts/shot.sh`   screenshot to `.screens/latest.png` (how Claude sees the app while developing it)

## Devices
Emulator (`./scripts/emu.sh`) is available but heavy on this Mac and has no Google Maps.
Keep only ONE device connected, or set `ANDROID_SERIAL=<serial>`.

## Multiple agents / worktrees sharing the phone
There is one phone and one app ID, so installs from different worktrees would overwrite each other.
The MCP server takes the same lock by itself and lets go after 60s idle, or on `release`.
**Never call `run.sh` / `adb` against the phone directly from an agent. Go through the lock:**

```
./scripts/on-phone.sh                 # build + install + launch + screenshot (.screens/latest.png)
./scripts/on-phone.sh -n login        # screenshot named .screens/login.png
./scripts/on-phone.sh -- adb shell input tap 500 900   # any command, under the lock
```
The lock is machine-wide (`~/.cache/mobile-computer-use/phone.lock`), queues callers, and self-heals if the holder dies.
Exit code 75 = timed out waiting (raise with `-t <seconds>`). Keep each locked session short: build/install, look, done.

`on-phone.sh` auto-unlocks the phone first (`scripts/unlock.sh`, PIN read from `~/.config/mobile-computer-use/phone-pin`, not in git).
To set it up on another Mac: `printf '<pin>' > ~/.config/mobile-computer-use/phone-pin && chmod 600 ~/.config/mobile-computer-use/phone-pin`.
