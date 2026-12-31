<img src="assets/icon.svg" width="64" height="64" alt="">

# mobileSkydive

Lets Claude Code, or Meta's Muse app, on your Mac control your Android phone: read the screen, tap, type, swipe and open apps.
It runs on the phone itself, as an accessibility service with an MCP server inside, and is reached over your Wi-Fi.
No USB debugging, wireless debugging, cloud or root. You can also talk to the phone itself, without a Mac: see [Talk](#talk). Created in [T3 Code](https://t3.codes).

```
Claude Code --stdio--> scripts/mcp.sh  on the Mac --encrypted, over Wi-Fi--> mobileSkydive app on the phone
Muse app ----runs----> scripts/muse.sh on the Mac --/
```

## Set up
1. Install the app on the phone: `./scripts/run.sh`. Only this step needs USB or wireless debugging; turn it off afterwards.
2. In the app, tap **Open Accessibility settings** and switch mobileSkydive on.
3. In the app, tap **Pair a computer**. On the Mac run `./scripts/pair.sh` and type the code.
   If the phone is not found, add the address shown in the app: `./scripts/pair.sh 192.168.1.20`.
4. Register it with Claude Code, once for every project: `claude mcp add -s user phone -- "$PWD/scripts/mcp.sh"`

Then just ask, e.g. "open Settings on my phone and tell me the Android version".
`./scripts/mcp.sh status` says whether the phone can be reached. Needs only Python 3.9 or newer on the Mac.

**To stop it:** press Stop on the "Claude is using this phone" notification, or use the switch in the app.

## Talk
A bubble on the phone that you talk to, and that does things on the phone while you talk. It needs no Mac.
1. In the app, under **Talk to your phone**, paste an [OpenRouter key](https://openrouter.ai/keys) and allow the microphone.
   Or put the key in `~/.config/mobileskydive/openrouter-key` on the Mac and run `./scripts/voice-key.sh`.
2. Tap the **Talk** icon among your apps, which you can put on the home screen, or the Talk tile in the quick settings.

- **Talking:** just talk, also while it is working or speaking: ask something else, change the task, or say "stop". Say goodbye or
  tap End to close it. Drag the bubble out of the way; tap it for Mute and End. It closes by itself after 3 quiet minutes.
- **Volume:** it uses the volume of calls on the loudspeaker. Press the volume buttons while it is open.
- **Approval:** buttons that send, pay or delete bring up an Allow button in the bubble. A spoken yes does not count.
- **Model:** GPT-Realtime 2.1 through OpenRouter, whose realtime API is in alpha and may change. It is set in `Voice.kt`. It is
  only for the bubble: Claude Code and Muse get the tools and nothing else, and think for themselves.
- **Cost:** a task takes about $0.05 to $0.10. OpenRouter wants at least $1 of credit to start a conversation.
- **Privacy:** while the bubble is open, what the microphone hears and what is on the screen goes to OpenRouter and on to Microsoft
  or OpenAI. Blocked apps stay hidden. Everyone in the room is heard, so mute or close it when you are done.
- The key is stored on the phone, where only this app can read it. Give it a spending limit.

## Muse
**No model of its own:** Muse does all the thinking, and this app only reads the screen and taps. The same goes for Claude Code.

For the Muse app on the Mac. Do steps 1 to 3 above, then run `./scripts/muse.sh setup` and paste what it prints into Muse.
Muse asks to turn on Filesystem and to run the program; macOS may ask to let Muse use the local network.

- **Why a command, not a connector:** Muse calls custom connectors from Meta's cloud, so the phone would have to be reachable
  from the internet. Muse can run programs on the Mac, so `muse.sh` does one thing on the phone, prints the new screen and stops.
- **Approval:** `tap_sensitive` opens a window on the Mac each time, even if Muse may always run the program. No answer in 60 s
  means no. So sending or paying needs you at the Mac.
- **Not a wall:** a program Muse runs can do what you can, such as read the access token. Turning on Filesystem is what allows
  that. Do not let Muse always run anything, only `muse.sh`, and do not give it computer control while it uses the phone:
  it could press Allow itself.
- **Screenshots** go to `~/Muse/phone/screen.jpg`, replaced each time and deleted on `release`.
- Between two steps another agent can take the phone. Muse then gets a "not on the screen" error, not a wrong tap.

## How it behaves
Tools: `look`, `tap`, `tap_sensitive`, `type_text`, `scroll`, `swipe`, `press`, `open_app`, `open_url`, `open_intent`,
`spotify_play`, `spotify_queue`, `spotify_add_to_playlist`, `list_apps`, `wait_for`, `release`.

- **Shortcuts:** `open_url` goes straight to, say, a Google Maps route or a Play Store search. `open_intent` starts an Android
  intent: a page of Settings, an alarm or timer, or a calendar event, message or email that is filled in but not saved or
  sent. Only the actions listed in `Intents.kt` are allowed, so it cannot call, pay or delete.
- **Spotify:** the `spotify_` tools find a song, check title and artist, and play it, queue up to 8 or add them to a playlist, all
  in one call. `spotify_queue` without songs shows the queue. They work the Spotify app by its screens, in English, so a
  Spotify update can break them; fix that in `Spotify.kt`. No Spotify login or API key is needed.
- **The list:** one line per element, top to bottom, such as `[12] button "More options" @475,259`. A row is named by its own
  texts, and its buttons are indented under it. What lies hidden under something else is left out, and a tap avoids whatever
  covers part of a button, such as a floating bubble. If a button has moved since the list was read, the tap follows it.
- **Screenshots:** taken when asked for, and by themselves when the list says too little (games, maps, videos). They have a grid with
  x,y written on it, to tap what is not in the list. `look` with `grid=false` gives the plain picture.
- **Taps by x,y** must say what is there, and are refused if that sounds like sending, paying, allowing or deleting. Some buttons,
  such as Allow in a permission dialog of Chrome, are kept out of the list by the phone. Press those yourself.
- **Several taps at once:** `tap` takes a list of `ids`, and checks the screen before each. On a calculator `type_text` presses the keys.
- **Loading:** every action waits up to 6 s for a screen that shows a spinner or "Loading", up to 2.5 s for one that is mostly empty.

- **Approval:** `tap` refuses buttons that look like send, pay, delete and so on. `tap_sensitive` does those and asks you
  every time, even in bypass mode. Buttons are recognised by their label or id, so an unlabelled one can slip through.
- **Blocked apps:** the screens of banking, payment, password and code apps are never shown. Edit the list in the app.
  Claude cannot see or use the mobileSkydive app itself. **But their notifications are not blocked:** Android does not say
  which app a notification belongs to, so if Claude opens the notifications it can read, say, a code from your bank.
- **Passwords:** it does not type into password fields. If the phone is locked with a PIN, you have to unlock it.
- **Connection:** encrypted, and only computers you paired can connect, from the local network. The Mac recognises the
  phone by its certificate and finds it again when its address changes. The Mac's access token is in `~/.config/mobileskydive/phone.json`:
  anyone with that file and on your Wi-Fi can control the phone. Remove a computer in the app to cut it off.
- **Privacy:** what is on the phone screen goes to Anthropic as part of the chat, or to Meta if you use Muse.
- **Step log:** every tool call is logged on the Mac with Claude's reason for it, what the phone returned and how long it
  took, in `~/.local/state/mobileskydive/steps`, one file per session (with Muse, per step). It holds the text of your screens and what was typed,
  is readable only by you, and is deleted after 30 days. Set `PHONE_LOG=off` for the MCP server to log nothing.
- **Limits:** apps can forbid screenshots; those come back black, but their text can often still be read.

## The code
- `app/`: `PhoneTools` (the tools), `PhoneReader` and `Screen` (what Claude sees), `Rules` and `Intents` (what it may
  not do), `Spotify`, `PhoneServer`, `HttpServer` and `Mcp` (the server), `Pairing`, `PhoneService` (ties it together).
- Talk: `Realtime` (the conversation), `Voice` (connects it to the network, sound and tools), `VoiceAudio`, `Bubble`, and `Talk`
  (the icon, the tile and the notification).
- `scripts/phone_bridge.py`: the Mac side.
- Tests, no phone needed: `./gradlew :app:testDebugUnitTest` and `uv run tests/test_bridge.py`.
- `evals/`: tasks for the real phone, see below.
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
The lock is machine-wide (`~/.cache/mobileskydive/phone.lock`), queues callers, and self-heals if the holder dies.
Exit code 75 = timed out waiting (raise with `-t <seconds>`). Keep each locked session short: build/install, look, done.

`on-phone.sh` auto-unlocks the phone first (`scripts/unlock.sh`, PIN read from `~/.config/mobileskydive/phone-pin`, not in git).
To set it up on another Mac: `printf '<pin>' > ~/.config/mobileskydive/phone-pin && chmod 600 ~/.config/mobileskydive/phone-pin`.
