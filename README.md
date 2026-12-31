<p align="center">
  <img src="assets/banner.png" alt="Mobile Computer Use: let Claude use your Android phone" width="100%">
</p>

<p align="center">
  <a href="https://github.com/will-melia/mobile-computer-use/actions/workflows/tests.yml"><img src="https://github.com/will-melia/mobile-computer-use/actions/workflows/tests.yml/badge.svg" alt="Tests"></a>
  <img src="https://img.shields.io/badge/Android-13%2B-3ddc84?logo=android&logoColor=white" alt="Android 13 or newer">
  <img src="https://img.shields.io/badge/MCP-server-c026d3" alt="MCP server">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="MIT license"></a>
</p>

**Mobile Computer Use lets [Claude Code](https://claude.com/claude-code), or Meta's Muse app, on your Mac control your Android phone:**
read the screen, tap, type, swipe and open apps.

It is an Android app with an MCP server inside. It works through Android's accessibility service and is reached over your own
Wi-Fi, so there is no root and no relay server in between, and USB debugging is needed only to install it.

Then you just ask:

> *"Open Settings on my phone and tell me the Android version."*
>
> *"How long is the walk from the Rijksmuseum to the Anne Frank House? Check in Maps."*
>
> *"Queue these three songs on Spotify."*

## What Claude sees

Not just pictures. Each screen is turned into a compact list of elements, which is quicker and cheaper to read and exact to tap.
A screenshot with a coordinate grid is added when the list says too little, as in games, maps and videos.

<p align="center">
  <img src="assets/what-claude-sees.png" alt="A calculator screenshot with a coordinate grid, beside the list of elements Claude gets for it" width="100%">
</p>

## How it works

```mermaid
flowchart LR
    subgraph Mac
        C[Claude Code] -->|MCP over stdio| B[phone_bridge.py]
        M[Muse app] -->|one command at a time| B
    end
    subgraph Phone[Android phone]
        A[Mobile Computer Use app] -->|accessibility service| S[Your apps]
    end
    B <-->|encrypted, local Wi-Fi| A
```

## Features

- **16 tools**, from `look`, `tap` and `type_text` to `open_intent` for alarms, Settings pages and pre-filled messages.
- **Shortcuts:** jumps straight to a Maps route or a store search with a link, without tapping through the app.
- **Spotify:** finds a song, checks the title and artist, then plays, queues or adds it to a playlist. No API key.
- **[Talk to your phone](docs/talk.md):** a floating voice bubble that does things while you speak. No Mac needed.
- **[Muse support](docs/muse.md):** the same phone tools for Meta's Muse app.
- **[Step log and evals](docs/development.md#evals-which-steps-are-wasted):** records why each step was taken, and marks the wasted ones.

## Safety

An agent with your phone deserves care. These are the guard rails, and their limits.

| | |
|---|---|
| **Asks first** | Buttons that look like send, pay or delete need your approval every time. They are recognised by label or id, so an unlabelled one can slip through. |
| **Hidden apps** | Banking, payment, password and code apps are never shown. Their **notifications are not blocked**. |
| **Passwords** | It does not type into password fields. |
| **Network** | Encrypted, local network only, and only computers you paired with a code on the phone. |
| **Off switch** | Press **Stop** on the notification, or use the switch in the app. |
| **Privacy** | What is on the screen goes to the model you use: Anthropic, Meta, or for Talk, OpenRouter and Microsoft or OpenAI. |

Read [how it behaves](docs/how-it-behaves.md) before you rely on any of them. This is a personal project: use it at your own risk.

## Quick start

**You need** an Android 13+ phone, and a Mac on the same Wi-Fi with Python 3.9+, plus
[Android Studio](https://developer.android.com/studio) to build the app.

<img src="assets/app.png" alt="The Mobile Computer Use app: the on switch, Talk, paired computers and hidden apps" width="270" align="right">

```sh
git clone https://github.com/will-melia/mobile-computer-use.git
cd mobile-computer-use
```

1. **Install the app.** With USB or wireless debugging on: `./scripts/run.sh`. Turn debugging off afterwards.
2. **Switch it on.** In the app, tap **Open Accessibility settings** and enable Mobile Computer Use.
3. **Pair your Mac.** In the app, tap **Pair a computer**, then run `./scripts/pair.sh` and type the code.
   If the phone is not found, add the address shown in the app: `./scripts/pair.sh 192.168.1.20`.
4. **Connect Claude Code**, once for every project:
   ```sh
   claude mcp add -s user phone -- "$PWD/scripts/mcp.sh"
   ```

`./scripts/mcp.sh status` says whether the phone can be reached.

<br clear="right">

## Documentation

| | |
|---|---|
| [How it behaves](docs/how-it-behaves.md) | Every tool, the element list, approvals, blocked apps, logging and limits |
| [Talk](docs/talk.md) | Voice control on the phone itself, and what it costs |
| [Muse](docs/muse.md) | Setting it up with Meta's Muse app |
| [Development](docs/development.md) | Code layout, tests, evals and working on a real phone |

## License

[MIT](LICENSE). Created in [T3 Code](https://t3.codes).
