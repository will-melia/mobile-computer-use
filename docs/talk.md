# Talk to your phone

[← Back to the README](../README.md)

A bubble on the phone that you talk to, and that does things on the phone while you talk. It needs no Mac.
1. In the app, under **Talk to your phone**, paste an [OpenRouter key](https://openrouter.ai/keys) and allow the microphone.
   Or put the key in `~/.config/mobile-computer-use/openrouter-key` on the Mac and run `./scripts/voice-key.sh`.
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
