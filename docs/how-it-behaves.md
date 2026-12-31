# How it behaves

[← Back to the README](../README.md)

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
  Claude cannot see or use the Mobile Computer Use app itself. **But their notifications are not blocked:** Android does not say
  which app a notification belongs to, so if Claude opens the notifications it can read, say, a code from your bank.
- **Passwords:** it does not type into password fields. If the phone is locked with a PIN, you have to unlock it.
- **Connection:** encrypted, and only computers you paired can connect, from the local network. The Mac recognises the
  phone by its certificate and finds it again when its address changes. The Mac's access token is in `~/.config/mobile-computer-use/phone.json`:
  anyone with that file and on your Wi-Fi can control the phone. Remove a computer in the app to cut it off.
- **Privacy:** what is on the phone screen goes to Anthropic as part of the chat, or to Meta if you use Muse.
- **Step log:** every tool call is logged on the Mac with Claude's reason for it, what the phone returned and how long it
  took, in `~/.local/state/mobile-computer-use/steps`, one file per session (with Muse, per step). It holds the text of your screens and what was typed,
  is readable only by you, and is deleted after 30 days. Set `PHONE_LOG=off` for the MCP server to log nothing.
- **Limits:** apps can forbid screenshots; those come back black, but their text can often still be read.
